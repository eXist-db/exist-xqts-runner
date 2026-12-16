/*
 * Copyright (C) 2018  The eXist Project
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU General Lesser Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.exist.xqts.runner

import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.{Files, Path}
import org.apache.pekko.actor.{Actor, ActorRef}
import org.exist.xqts.runner.TestCaseRunnerActor.RunTestCase
import org.exist.xqts.runner.XQTSParserActor._
import TestCaseRunnerActor._
import IgnorableWrapper._
import org.exist.xqts.runner.ExistServer._
import org.exist.xquery.value._

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Properties
import java.util.regex.Pattern
import cats.effect.IO
import cats.effect.unsafe.IORuntime
import cats.syntax.either._
import org.exist.dom.memtree.DocumentImpl
import org.exist.xqts.runner.AssertTypeParser.TypeNode.{ExistTypeDescription, ExplicitExistTypeDescription, WildcardExistTypeDescription}
import org.exist.xqts.runner.CommonResourceCacheActor.{CachedResource, GetResource, ResourceGetError}
import org.exist.xqts.runner.XQTSRunnerActor.{RanTestCase, RunningTestCase}
import org.xmlunit.XMLUnitException
import org.xmlunit.diff.{Comparison, ComparisonType, DefaultComparisonFormatter}

import scala.annotation.unused
import scala.util.{Failure, Success}
import scala.util.control.NonFatal

/**
 * Actor that executes an XQTS test-case
 * and checks the results against the
 * assertions specified in the test-case.
 *
 * @param existServer              The eXist-db server to execute the test case against.
 * @param commonResourceCacheActor An actor for retrieving common resources.
 * @author Adam Retter <adam@evolvedbinary.com>
 */
/**
 * @param storeUpdateSources whether XQuery Update tests run against their source documents stored
 *                           in the database, rather than against in-memory copies.
 */
class TestCaseRunnerActor(existServer: ExistServer, commonResourceCacheActor: ActorRef, storeUpdateSources: Boolean) extends Actor {

  private val logger = Logger(classOf[TestCaseRunnerActor])

  private var awaitingSchemas: Map[Path, Seq[TestCaseId]] = Map.empty
  private var awaitingSources: Map[Path, Seq[TestCaseId]] = Map.empty
  private var awaitingResources: Map[Path, Seq[TestCaseId]] = Map.empty
  private var awaitingQueryStr: Map[Path, Seq[TestCaseId]] = Map.empty
  private var pendingTestCases: Map[TestCaseId, PendingTestCase] = Map.empty

  override def receive: Receive = {

    case rtc@RunTestCase(testSetRef, testCase, manager) =>
      testCase.test match {
        case Some(Left(_)) =>
          testCase.environment match {
            //TODO(AR) on the line below, and the line below that, we use `.filter(_.file.nonEmpty)` to skip schemas here which don't have a `file` attribute... this is temporary! Ultimately we will need the xqts-driver or eXist-db to recognise and resolve them
            case Some(environment) if (environment.schemas.filter(_.file.nonEmpty).nonEmpty || environment.sources.nonEmpty || environment.resources.nonEmpty || environment.collections.flatMap(_.sources).nonEmpty) =>
              val requiredSchemas = environment.schemas.filter(_.file.nonEmpty)
              requiredSchemas.map(schema => commonResourceCacheActor ! GetResource(schema.file.get))
              awaitingSchemas = merge(awaitingSchemas)((testSetRef.name, testCase.name), requiredSchemas.map(schema => () => schema.file.get))

              environment.sources.map(source => commonResourceCacheActor ! GetResource(source.file))
              awaitingSources = merge(awaitingSources)((testSetRef.name, testCase.name), environment.sources.map(source => () => source.file))
              environment.resources.map(resource => commonResourceCacheActor ! GetResource(resource.file))
              awaitingResources = merge(awaitingResources)((testSetRef.name, testCase.name), environment.resources.map(resource => () => resource.file))
              environment.collections.map(_.sources.map(source => commonResourceCacheActor ! GetResource(source.file)))
              awaitingSources = merge(awaitingSources)((testSetRef.name, testCase.name), environment.collections.flatMap(_.sources).map(source => () => source.file))

              pendingTestCases = addIfNotPresent(pendingTestCases)(rtc)

            case _ =>
              // we have everything we need - schedule the test case
              self ! RunTestCaseInternal(rtc, ResolvedEnvironment())
          }

        case Some(Right(queryPath)) =>
          commonResourceCacheActor ! GetResource(queryPath)
          awaitingQueryStr = merge1(awaitingQueryStr)((testSetRef.name, testCase.name), queryPath)

          testCase.environment match {
            //TODO(AR) on the line below, and the line below that, we use `.filter(_.file.nonEmpty)` to skip schemas here which don't have a `file` attribute... this is temporary! Ultimately we will need the xqts-driver or eXist-db to recognise and resolve them
            case Some(environment) if (environment.schemas.filter(_.file.nonEmpty).nonEmpty || environment.sources.nonEmpty || environment.resources.nonEmpty || environment.collections.flatMap(_.sources).nonEmpty) =>
              val requiredSchemas = environment.schemas.filter(_.file.nonEmpty)
              requiredSchemas.map(schema => commonResourceCacheActor ! GetResource(schema.file.get))
              awaitingSchemas = merge(awaitingSchemas)((testSetRef.name, testCase.name), requiredSchemas.map(schema => () => schema.file.get))

              environment.sources.map(source => commonResourceCacheActor ! GetResource(source.file))
              awaitingSources = merge(awaitingSources)((testSetRef.name, testCase.name), environment.sources.map(source => () => source.file))
              environment.resources.map(resource => commonResourceCacheActor ! GetResource(resource.file))
              awaitingResources = merge(awaitingResources)((testSetRef.name, testCase.name), environment.resources.map(resource => () => resource.file))
              environment.collections.map(_.sources.map(source => commonResourceCacheActor ! GetResource(source.file)))
              awaitingSources = merge(awaitingSources)((testSetRef.name, testCase.name), environment.collections.flatMap(_.sources).map(source => () => source.file))

              pendingTestCases = addIfNotPresent(pendingTestCases)(rtc)
            case _ =>
              // we are awaiting the queryStr
              pendingTestCases = addIfNotPresent(pendingTestCases)(rtc)
          }

        case None =>
          // No main test query - check if this is an update-only test case
          if (testCase.updateTests.nonEmpty) {
              // Update-only test with inline queries - handle like a normal inline test
              // Check if any update test uses external files
              val externalQueryFiles = testCase.updateTests.collect { case Right(path) => path }
              externalQueryFiles.foreach(queryPath => {
                commonResourceCacheActor ! GetResource(queryPath)
                awaitingQueryStr = merge1(awaitingQueryStr)((testSetRef.name, testCase.name), queryPath)
              })

              testCase.environment match {
                case Some(environment) if (environment.schemas.filter(_.file.nonEmpty).nonEmpty || environment.sources.nonEmpty || environment.resources.nonEmpty || environment.collections.flatMap(_.sources).nonEmpty) =>
                  val requiredSchemas = environment.schemas.filter(_.file.nonEmpty)
                  requiredSchemas.map(schema => commonResourceCacheActor ! GetResource(schema.file.get))
                  awaitingSchemas = merge(awaitingSchemas)((testSetRef.name, testCase.name), requiredSchemas.map(schema => () => schema.file.get))

                  environment.sources.map(source => commonResourceCacheActor ! GetResource(source.file))
                  awaitingSources = merge(awaitingSources)((testSetRef.name, testCase.name), environment.sources.map(source => () => source.file))
                  environment.resources.map(resource => commonResourceCacheActor ! GetResource(resource.file))
                  awaitingResources = merge(awaitingResources)((testSetRef.name, testCase.name), environment.resources.map(resource => () => resource.file))
                  environment.collections.map(_.sources.map(source => commonResourceCacheActor ! GetResource(source.file)))
                  awaitingSources = merge(awaitingSources)((testSetRef.name, testCase.name), environment.collections.flatMap(_.sources).map(source => () => source.file))

                  pendingTestCases = addIfNotPresent(pendingTestCases)(rtc)

                case _ =>
                  if (externalQueryFiles.nonEmpty) {
                    // we are awaiting external query files
                    pendingTestCases = addIfNotPresent(pendingTestCases)(rtc)
                  } else {
                    // we have everything we need - schedule the test case
                    self ! RunTestCaseInternal(rtc, ResolvedEnvironment())
                  }
              }
          } else {
              // error - truly invalid test case (no test and no updateTests)
              //TODO(AR) detect this in catalog parser and inform the manager there!
              //TODO(AR) replace these two messages with InvalidTestCase() - and let the manager deal with it
              manager ! RunningTestCase(testSetRef, testCase.name)
              manager ! RanTestCase(testSetRef, ErrorResult(testSetRef.name, testCase.name, -1, -1, new IllegalStateException("Invalid Test Case: No test defined for test-case")))
          }
      }


    case CachedResource(path, value) =>
      val testCasesAwaitingSchema = awaitingSchemas.get(path).getOrElse(Seq.empty)
      pendingTestCases = addSchemas(pendingTestCases)(testCasesAwaitingSchema, path, value)
      awaitingSchemas = awaitingSchemas - path

      val testCasesAwaitingSources = awaitingSources.get(path).getOrElse(Seq.empty)
      pendingTestCases = addSources(pendingTestCases)(testCasesAwaitingSources, path, value)
      awaitingSources = awaitingSources - path

      val testCasesAwaitingResources = awaitingResources.get(path).getOrElse(Seq.empty)
      pendingTestCases = addResources(pendingTestCases)(testCasesAwaitingResources, path, value)
      awaitingResources = awaitingResources - path

      val testCasesAwaitingQueryStr = awaitingQueryStr.get(path).getOrElse(Seq.empty)
      pendingTestCases = addQueryStrs(pendingTestCases)(testCasesAwaitingQueryStr, path, value)
      awaitingQueryStr = awaitingQueryStr - path

      // check if we have any test cases that are no longer pending
      val allUpdatedPendingTestCases = testCasesAwaitingSchema.toSet ++ testCasesAwaitingSources.toSet ++ testCasesAwaitingResources.toSet ++ testCasesAwaitingQueryStr.toSet
      val fulfilledPendingTestCaseIds = allUpdatedPendingTestCases
        .filter(updatedPendingTestCase => notIn(awaitingSchemas)(updatedPendingTestCase) && notIn(awaitingSources)(updatedPendingTestCase) && notIn(awaitingResources)(updatedPendingTestCase) && notIn(awaitingQueryStr)(updatedPendingTestCase))
      val fulfilledPendingTestCases = fulfilledPendingTestCaseIds.flatMap { fulfilledPendingTestCaseId =>
        val pendingTestCase = pendingTestCases.get(fulfilledPendingTestCaseId)
        if (pendingTestCase.isEmpty) {
          logger.warn(s"Ignoring fulfilled resource for unknown pending Test Case: $fulfilledPendingTestCaseId")
        }
        pendingTestCase
      }

      // fulfilledPendingTestCases now have everything they need to run
      fulfilledPendingTestCases.map(fulfilledPendingTestCase =>
        // we have everything we need - schedule the test case
        self ! RunTestCaseInternal(fulfilledPendingTestCase.runTestCase, fulfilledPendingTestCase.resolvedEnvironment)
      )
      pendingTestCases = pendingTestCases -- fulfilledPendingTestCaseIds


    case ResourceGetError(path, error) =>
      val testCasesAwaitingSchema = awaitingSchemas.get(path).getOrElse(Seq.empty)
      val testCasesAwaitingSources = awaitingSources.get(path).getOrElse(Seq.empty)
      val testCasesAwaitingResources = awaitingResources.get(path).getOrElse(Seq.empty)
      val testCasesAwaitingQueryStr = awaitingQueryStr.get(path).getOrElse(Seq.empty)

      // these are the test cases which were waiting for the the resource
      val pathPendingTestCaseIds = testCasesAwaitingSchema.toSet ++ testCasesAwaitingSources.toSet ++ testCasesAwaitingResources.toSet ++ testCasesAwaitingQueryStr

      // without the resource we cannot complete the test case, so we have to fail it
      for {
        pathPendingTestCaseId <- pathPendingTestCaseIds
        pendingTestCase <- pendingTestCases.get(pathPendingTestCaseId)
      } {
        val manager = pendingTestCase.runTestCase.manager
        val testSetRef = pendingTestCase.runTestCase.testSetRef
        val testCase = pendingTestCase.runTestCase.testCase

        //TODO(AR) replace these two messages with InvalidTestCase() - and let the manager deal with it
        manager ! RunningTestCase(testSetRef, testCase.name)
        manager ! RanTestCase(testSetRef, ErrorResult(testSetRef.name, testCase.name, -1, -1, error))
      }
      awaitingSchemas = awaitingSchemas - path
      awaitingSources = awaitingSources - path
      awaitingResources = awaitingResources - path
      awaitingQueryStr = awaitingQueryStr - path
      pendingTestCases = pendingTestCases -- pathPendingTestCaseIds


    case RunTestCaseInternal(RunTestCase(testSetRef, testCase, manager), resolvedEnvironment) =>
      manager ! RunningTestCase(testSetRef, testCase.name)
      // actually run the test case!
      // NOTE: every RunningTestCase MUST be answered by a RanTestCase — an
      // uncaught throw here would leave the manager waiting for this test
      // case forever, and its result absent from the JUnit output (issue #74).
      val result = try {
        runTestCaseWithExist(testSetRef.xqtsVersion, testSetRef.name, testCase, resolvedEnvironment)
      } catch {
        // NonFatal deliberately excludes OutOfMemoryError, which
        // runTestCaseWithExist intentionally rethrows
        case scala.util.control.NonFatal(t) =>
          logger.error(s"Uncaught error whilst executing Test Case: ${testSetRef.name}/${testCase.name}", t)
          ErrorResult(testSetRef.name, testCase.name, -1, -1, t)
      }
      manager ! RanTestCase(testSetRef, result)
  }

  /**
   * Execute an XQTS test-case against eXist-db.
   *
   * @param xqtsVersion         the XQTS version being run (used to pick a default
   *                            `xquery version` for `+`-form spec deps).
   * @param testSetName         the name of the test-set of which the test-case is a part.
   * @param testCase            the test-case to execute.
   * @param resolvedEnvironment the environment resources for the test-case.
   * @return the result of executing the XQTS test-case.
   */
  private def runTestCaseWithExist(xqtsVersion: XQTSVersion, testSetName: TestSetName, testCase: TestCase, resolvedEnvironment: ResolvedEnvironment): TestResult = {
    try {
      runTestCase(existServer.getConnection(), xqtsVersion, testSetName, testCase, resolvedEnvironment)
    } catch {
      case e: java.lang.OutOfMemoryError =>
        System.err.println(s"OutOfMemoryError: $testSetName ${testCase.name}")
        throw e
    }
  }

  /**
   * Prepend an `xquery version "..."` declaration to a test query so eXist
   * applies the correct language semantics. The version is chosen from the
   * test's `spec` dependency and the suite being run.
   *
   * Selection by `spec`-dependency input (see the README "XQuery version hints"
   * section for the full rationale and a glossary of the easily-confused
   * `XQ31` / `XQTS_3_1` / `"3.1"` tokens):
   *
   *   - `XQ40`                        -> prepend `"4.0"`
   *   - `XQ31+` (any `+`, "or later") -> the suite floor: `"3.1"` for
   *                                      `XQTS_3_1` / `XQTS_HEAD`, else `"4.0"`
   *   - `XQ31` / `XQ30` / `XQ10`      -> that exact version (highest wins)
   *   - no `spec` dependency, or the query already declares a version
   *                                   -> unchanged
   */
  private def applyVersionHint(query: String, deps: Seq[Dependency], xqtsVersion: XQTSVersion): String = {
    if (query.contains("xquery version") || query.contains("module namespace")) {
      return query
    }
    val specDeps = deps.filter(d => d.`type` == DependencyType.Spec && d.satisfied)
    if (specDeps.isEmpty) {
      return query
    }
    val acceptsAnyLater = specDeps.exists(_.value.contains("+"))
    val specs = specDeps.flatMap(_.value.split(' ').toSeq).filter(_.nonEmpty).toSet
    val plusFormVersion = xqtsVersion match {
      case XQTS_3_1  => "3.1"
      case XQTS_HEAD => "3.1"  // HEAD = live qt3tests master = final XQ 3.1 Rec + corrections
      case XQTS_QT4  => "3.1"  // qt4tests runs in XQ 3.1 mode on eXist 7 (XQ40-requiring tests are
                               // skipped via spec deps); revisit if/when an XQ4 mode enables XQ40
      case _         => "4.0"
    }
    val version =
      if (specs.contains("XQ40")) Some("4.0")
      else if (acceptsAnyLater) Some(plusFormVersion)
      else if (specs.contains("XQ31")) Some("3.1")
      else if (specs.contains("XQ30")) Some("3.0")
      else if (specs.contains("XQ10")) Some("1.0")
      else None
    version match {
      case Some(v) => "xquery version \"" + v + "\";\n" + query
      case None    => query
    }
  }

  /**
   * Run's an XQTS test-case against eXist-db.
   *
   * @param connection          a connection to an eXist-db server.
   * @param xqtsVersion         the XQTS version being run (used to pick a default
   *                            `xquery version` for `+`-form spec deps).
   * @param testSetName         the name of the test-set of which the test-case is a part.
   * @param testCase            the test-case to execute.
   * @param resolvedEnvironment the environment resources for the test-case.
   * @return the result of executing the XQTS test-case.
   */
  @throws(classOf[OutOfMemoryError])
  private def runTestCase(connection: ExistConnection, xqtsVersion: XQTSVersion, testSetName: TestSetName, testCase: TestCase, resolvedEnvironment: ResolvedEnvironment): TestResult = {
    // Set up sandpit if the environment defines one
    val sandpitTempDir: Option[Path] = testCase.environment.flatMap(_.sandpit).map { sandpit =>
      val tempDir = Files.createTempDirectory("xqts-sandpit-")
      copyDirectory(sandpit.path, tempDir)
      tempDir
    }

    try {
      // If sandpit is active, override the static base URI to point to the temp directory
      val effectiveTestCase = sandpitTempDir match {
        case Some(tempDir) =>
          val sandpitBaseUri = tempDir.toUri.toString
          testCase.copy(environment = testCase.environment.map(_.copy(staticBaseUri = Some(sandpitBaseUri))))
        case None => testCase
      }

      if (effectiveTestCase.updateTests.nonEmpty) {
        runUpdateTestCase(connection, testSetName, effectiveTestCase, resolvedEnvironment)
      } else {
        runNonUpdateTestCase(connection, xqtsVersion, testSetName, effectiveTestCase, resolvedEnvironment)
      }
    } finally {
      // Clean up sandpit temp directory
      sandpitTempDir.foreach(deleteDirectory)
    }
  }

  /** Recursively copy a directory tree. */
  private def copyDirectory(source: Path, target: Path): Unit = {
    Files.walk(source).forEach { sourcePath =>
      val targetPath = target.resolve(source.relativize(sourcePath))
      if (Files.isDirectory(sourcePath)) {
        Files.createDirectories(targetPath)
      } else {
        Files.copy(sourcePath, targetPath)
      }
    }
  }

  /** Recursively delete a directory tree. */
  private def deleteDirectory(dir: Path): Unit = {
    try {
      Files.walk(dir)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(Files.delete(_))
    } catch {
      case _: IOException => // best-effort cleanup
    }
  }

  /**
   * Run a non-update (standard) XQTS test-case.
   *
   * @param connection          a connection to an eXist-db server.
   * @param testSetName         the name of the test-set of which the test-case is a part.
   * @param testCase            the test-case to execute.
   * @param resolvedEnvironment the environment resources for the test-case.
   * @return the result of executing the XQTS test-case.
   */
  @throws(classOf[OutOfMemoryError])
  private def runNonUpdateTestCase(connection: ExistConnection, xqtsVersion: XQTSVersion, testSetName: TestSetName, testCase: TestCase, resolvedEnvironment: ResolvedEnvironment): TestResult = {
    testCase.test match {
      case Some(test) =>

        // get the XQuery to execute, prepending a version declaration when the
        // test's spec dependencies indicate a version older than the runner default.
        val rawQuery: String = test.map(_ => resolvedEnvironment.resolvedQuery.get).merge
        val queryString = applyVersionHint(rawQuery, testCase.dependencies, xqtsVersion)

        // get the static baseURI for the XQuery
        val baseUri = testCase.environment
          .flatMap(_.staticBaseUri.orElse(Some(testCase.file.toUri.toString)))
          .filterNot(_ == "#UNDEFINED")

        // get the default collation if declared in the environment
        val defaultCollation = ExistConnection.defaultCollationUri(testCase.environment)

        // execute the query
        getDynamicContextAvailableDocuments(connection)(testCase, resolvedEnvironment).flatMap(availableDocuments =>
          getDynamicContextAvailableCollections(connection)(testCase, resolvedEnvironment).flatMap(availableCollections =>
            getDynamicContextAvailableTextResources(connection)(testCase, resolvedEnvironment).flatMap(availableTextResources =>
              getVariableDeclarations(connection)(testCase, resolvedEnvironment).flatMap(variableDeclarations =>
                getContextSequence(connection)(testCase, resolvedEnvironment, baseUri, availableDocuments, availableCollections, availableTextResources, variableDeclarations, defaultCollation).flatMap(contextSequence =>
                  connection.executeQuery(
                    queryString,
                    false,
                    baseUri,
                    contextSequence,
                    availableDocuments,
                    availableCollections,
                    availableTextResources,
                    testCase.environment.map(_.namespaces).getOrElse(List.empty),
                    variableDeclarations,
                    testCase.environment.map(_.decimalFormats).getOrElse(List.empty),
                    testCase.modules,
                    TestCaseRunnerActor.requiresXPath1Compatibility(testCase.dependencies),
                    defaultCollation
                  )
                )
              )
            )
          )
        ) match {

          // exception occurred whilst executing the query
          case Left(existServerException) =>
            ErrorResult(testSetName, testCase.name, existServerException.compilationTime, existServerException.executionTime, existServerException)

          case Right(res @ Result(result, compilationTime, executionTime)) =>
            result match {

              // executing query returned an error
              case Left(queryError) =>
                matchQueryError(testSetName, testCase.name, compilationTime, executionTime, testCase.result, queryError)

              // executing query returned a result
              case Right(queryResult) if (queryResult == null) =>
                ErrorResult(testSetName, testCase.name, compilationTime, executionTime, new IllegalStateException("eXist-db returned null from the query, this should never happen!"))

              case Right(queryResult) =>
                testCase.result match {
                  case (Some(expectedError: Error)) => // expected an error, but got a query result
                    FailureResult(testSetName, testCase.name, compilationTime, executionTime, failureMessage(connection)(expectedError, queryResult))

                  case (Some(expectedResult)) =>
                    val envNamespaces = testCase.environment.map(_.namespaces).getOrElse(List.empty)
                    try {
                      processAssertion(connection, testSetName, testCase.name, compilationTime, executionTime, envNamespaces, serializationProperties = res.serializationProperties)(expectedResult, queryResult)
                    } catch {
                      // Don't let comparison-path exceptions surface as JUnit <error>; convert to a
                      // normal <failure> so triage can see the exception detail without aborting the run.
                      case t: Throwable =>
                        FailureResult(testSetName, testCase.name, compilationTime, executionTime, s"comparison threw: ${t.getClass.getName}: ${t.getMessage}")
                    }

                  case None =>
                    ErrorResult(testSetName, testCase.name, compilationTime, executionTime, new IllegalStateException("No defined expected result"))
                }
            }
        }

      case None =>
        ErrorResult(testSetName, testCase.name, -1, -1, new IllegalStateException("No test defined for test-case"))
    }
  }

  /**
   * Run an XQuery Update XQTS test-case.
   *
   * Update tests have two phases:
   * 1. Execute the update query (with update="true") which modifies the source document(s)
   * 2. Execute the verification query against the modified document(s) and check the result
   */
  @throws(classOf[OutOfMemoryError])
  private def runUpdateTestCase(connection: ExistConnection, testSetName: TestSetName, testCase: TestCase, resolvedEnvironment: ResolvedEnvironment): TestResult = {
    // fn:put can only store to the database, and a test reads what it stored back with fn:doc,
    // both relative to the static base URI: a test that calls fn:put gets a base URI in a
    // collection of its own, for its queries and its assertions
    val putBaseUri: Option[String] = if (callsFnPut(testCase)) Some(putSandpitBaseUri(testSetName, testCase.name)) else None
    val baseUri = putBaseUri.orElse(testCase.environment
      .flatMap(_.staticBaseUri.orElse(Some(testCase.file.toUri.toString)))
      .filterNot(_ == "#UNDEFINED"))

    // Parse source documents once, so the same in-memory document objects are shared between update and verification queries
    val parsedSources: Either[ExistServerException, List[(Source, org.exist.dom.memtree.DocumentImpl)]] = {
      val initAccum: Either[ExistServerException, List[(Source, org.exist.dom.memtree.DocumentImpl)]] = Right(List.empty)
      testCase.environment
        .map(_.sources)
        .getOrElse(List.empty)
        .foldLeft(initAccum) { case (accum, source) =>
          accum.flatMap { results =>
            resolveSource(resolvedEnvironment, source)
              .flatMap(rs => SAXParser.parseXml(rs.data).map(doc => {
                doc.setDocumentURI(rs.path.toUri.toString)
                (source, doc) +: results
              }))
          }
        }
    }

    try {
    parsedSources match {
      case Left(error) =>
        ErrorResult(testSetName, testCase.name, error.compilationTime, error.executionTime, error)

      case Right(parsedDocs) =>
        // In memory by default; with --store-update-sources, stored copies, so the updates take
        // eXist-db's persistent path, which is where applications use them.
        val storedPaths: Option[List[(Source, String)]] = if (storeUpdateSources) {
          storeSources(connection, testSetName, testCase.name, parsedDocs) match {
            case Left(error) =>
              return ErrorResult(testSetName, testCase.name, error.compilationTime, error.executionTime, error)
            case Right(paths) => Some(paths)
          }
        } else {
          None
        }
        // ...and the environment's <param> declarations, as a non-update test binds them
        val params: List[(String, Sequence)] = getParams(connection)(testCase) match {
          case Left(error) =>
            return ErrorResult(testSetName, testCase.name, error.compilationTime, error.executionTime, error)
          case Right(values) => values
        }

        // In memory, the same parsed documents are bound on every step, so the updates accumulate on
        // them. Stored, each step reads the documents afresh by path, as a separate query would.
        def sourceDocs: List[(Source, Sequence)] = storedPaths match {
          case Some(paths) => paths.map { case (source, path) => (source, readStoredDocument(connection, path)) }
          case None => parsedDocs.map { case (source, doc) => (source, doc: Sequence) }
        }
        // Build variable declarations from the source docs (for external variables like $input-context).
        // Each step reads the sources once (sourceDocs), and derives both of these from that read.
        def externalVarDocs(docs: List[(Source, Sequence)]): List[(String, Sequence)] = params ++ docs.filter { case (source, _) =>
          source.role.exists(_.isInstanceOf[ExternalVariableRole])
        }.map { case (source, doc) =>
          (source.role.get.asInstanceOf[ExternalVariableRole].name, doc)
        }

        // Build context sequence from source with role="." (context item)
        // For update tests, also fall back to the first mutable source as context
        def contextDoc(docs: List[(Source, Sequence)]): Option[Sequence] = docs.find { case (source, _) =>
          source.role.exists(Role.isContextItem)
        }.map { case (_, doc) => doc }
          .orElse(docs.find { case (source, _) => source.mutable }.map { case (_, doc) => doc })

        // Phase 1: Execute all update queries sequentially.
        // Each step shares the same in-memory documents, so mutations accumulate.
        // For copy-modify-return expressions, the update query itself returns a value
        // that may be needed for assertion checking (when no verification query exists).
        val updateStepsResult: Either[TestResult, (Long, Long, Option[(Sequence, Properties)])] = {
          var totalCompilationTime: Long = 0
          var totalExecutionTime: Long = 0
          var earlyResult: Option[TestResult] = None
          var lastUpdateResult: Option[(Sequence, Properties)] = None

          val iter = testCase.updateTests.iterator
          while (iter.hasNext && earlyResult.isEmpty) {
            val step = iter.next()
            val queryString: String = step match {
              case Left(query) => query
              case Right(_) => resolvedEnvironment.resolvedQuery.get
            }

            val docs = sourceDocs
            connection.executeQuery(
              queryString, false, baseUri, contextDoc(docs),
              Seq.empty, Seq.empty, Seq.empty,
              testCase.environment.map(_.namespaces).getOrElse(List.empty),
              externalVarDocs(docs),
              testCase.environment.map(_.decimalFormats).getOrElse(List.empty),
              testCase.modules, false
            ) match {
              case Left(ex) =>
                earlyResult = Some(ErrorResult(testSetName, testCase.name, ex.compilationTime, ex.executionTime, ex))

              case Right(res @ Result(result, ct, et)) =>
                totalCompilationTime += ct
                totalExecutionTime += et
                result match {
                  case Left(queryError) =>
                    // An update step raised an error — check if expected
                    earlyResult = Some(matchQueryError(testSetName, testCase.name, totalCompilationTime, totalExecutionTime, testCase.result, queryError))
                  case Right(queryResult) =>
                    // Save result — needed for copy-modify-return assertions
                    if (queryResult != null && queryResult.getItemCount > 0) {
                      lastUpdateResult = Some((queryResult, res.serializationProperties))
                    }
                }
            }
          }

          earlyResult match {
            case Some(result) => Left(result)
            case None => Right((totalCompilationTime, totalExecutionTime, lastUpdateResult))
          }
        }

        updateStepsResult match {
          case Left(terminalResult) => terminalResult

          case Right((updateCompTime, updateExecTime, lastUpdateResult)) =>
            // Phase 2: Execute verification query
            testCase.test match {
              case Some(verifyTest) =>
                val verifyQueryString: String = verifyTest match {
                  case Left(query) => query
                  case Right(_) => resolvedEnvironment.resolvedQuery.get
                }

                // For verification, use the first mutable source as context item (now modified by updates)
                val docs = sourceDocs
                val verifyContextDoc: Option[Sequence] = docs.find { case (source, _) =>
                  source.mutable
                }.map { case (_, doc) => doc }
                  .orElse(contextDoc(docs))

                connection.executeQuery(
                  verifyQueryString, false, baseUri, verifyContextDoc,
                  Seq.empty, Seq.empty, Seq.empty,
                  testCase.environment.map(_.namespaces).getOrElse(List.empty),
                  externalVarDocs(docs),
                  testCase.environment.map(_.decimalFormats).getOrElse(List.empty),
                  testCase.modules, false
                ) match {
                  case Left(ex) =>
                    ErrorResult(testSetName, testCase.name, ex.compilationTime, ex.executionTime, ex)

                  case Right(verifyRes @ Result(verifyResultValue, compilationTime, executionTime)) =>
                    verifyResultValue match {
                      case Left(queryError) =>
                        matchQueryError(testSetName, testCase.name, compilationTime, executionTime, testCase.result, queryError)

                      case Right(null) =>
                        ErrorResult(testSetName, testCase.name, compilationTime, executionTime, new IllegalStateException("eXist-db returned null from the verification query"))

                      case Right(queryResult) =>
                        testCase.result match {
                          case Some(expectedError: Error) =>
                            FailureResult(testSetName, testCase.name, compilationTime, executionTime, failureMessage(connection)(expectedError, queryResult))
                          case Some(expectedResult) =>
                            val envNamespaces = testCase.environment.map(_.namespaces).getOrElse(List.empty)
                            assertSafely(testSetName, testCase.name, compilationTime, executionTime)(processAssertion(connection, testSetName, testCase.name, compilationTime, executionTime, envNamespaces, putBaseUri, verifyRes.serializationProperties)(expectedResult, queryResult))
                          case None =>
                            ErrorResult(testSetName, testCase.name, compilationTime, executionTime, new IllegalStateException("No defined expected result"))
                        }
                    }
                }

              case None =>
                // No verification query — update-only test or copy-modify-return
                testCase.result match {
                  case Some(expectedError: Error) =>
                    // Expected an error but the update succeeded — failure
                    FailureResult(testSetName, testCase.name, updateCompTime, updateExecTime, failureMessage(connection)(expectedError, new org.exist.xquery.value.EmptySequence()))
                  case Some(expectedResult) if lastUpdateResult.isDefined =>
                    // Copy-modify-return: use the update expression's return value for assertion
                    val envNamespaces = testCase.environment.map(_.namespaces).getOrElse(List.empty)
                    val (updateSeq, updateSerProps) = lastUpdateResult.get
                    assertSafely(testSetName, testCase.name, updateCompTime, updateExecTime)(processAssertion(connection, testSetName, testCase.name, updateCompTime, updateExecTime, envNamespaces, putBaseUri, updateSerProps)(expectedResult, updateSeq))
                  case Some(expectedResult) =>
                    // No verification query and no update result: the updating expression's result
                    // is the empty sequence, and the assertion checks the effect on its own (e.g.
                    // fn:put's, by reading the stored document back)
                    val envNamespaces = testCase.environment.map(_.namespaces).getOrElse(List.empty)
                    assertSafely(testSetName, testCase.name, updateCompTime, updateExecTime)(processAssertion(connection, testSetName, testCase.name, updateCompTime, updateExecTime, envNamespaces, putBaseUri)(expectedResult, Sequence.EMPTY_SEQUENCE))
                  case None =>
                    PassResult(testSetName, testCase.name, updateCompTime, updateExecTime)
                }
            }
        }
    }
    } catch {
      // e.g. a stored source that could not be read back: fail this test case, not the actor
      case NonFatal(e) =>
        ErrorResult(testSetName, testCase.name, 0, 0, e)
    } finally {
      if (storeUpdateSources) {
        removeStoredSources(connection, testSetName, testCase.name)
      }
      if (putBaseUri.isDefined) {
        removeCollectionLogged(connection, PUT_SANDPIT_ROOT + "/" + storedSourcesCollection(testSetName, testCase.name))
      }
    }
  }

  /**
   * Don't let an exception from comparing an update test's result surface as a crashed actor;
   * report it as a failure, as the non-update path does.
   */
  private def assertSafely(testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: Long, executionTime: Long)(assertion: => TestResult): TestResult =
    try {
      assertion
    } catch {
      case NonFatal(t) =>
        FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"comparison threw: ${t.getClass.getName}: ${t.getMessage}")
    }

  /** Removes a collection, logging rather than ignoring a failure to. */
  private def removeCollectionLogged(connection: ExistConnection, collectionPath: String): Unit =
    connection.removeCollection(collectionPath).left.foreach(e => logger.warn(s"Could not remove $collectionPath: ${e.getMessage}", e))


  private val STORED_SOURCES_ROOT = "/db/xqts-update-sources"

  /** The collection under which update tests that call fn:put store their documents. */
  private val PUT_SANDPIT_ROOT = "/db/xqts-update-sandpit"

  /** A call of fn:put, prefixed or not, in a query of the test. */
  private val FN_PUT_CALL = java.util.regex.Pattern.compile("(?:^|[^\\w.:-])(?:fn:)?put\\s*\\(")

  private def callsFnPut(testCase: TestCase): Boolean =
    (testCase.test.toSeq ++ testCase.updateTests).exists {
      case Left(query) => FN_PUT_CALL.matcher(query).find()
      case Right(_) => false
    }

  /**
   * The static base URI of an update test that calls fn:put: a collection of its own, one level
   * down, as the test's file is, so that a URI such as ../results/sandpit/put-001.xml stays
   * within the collection.
   */
  private def putSandpitBaseUri(testSetName: TestSetName, testCaseName: TestCaseName): String =
    "xmldb:exist://" + PUT_SANDPIT_ROOT + "/" + storedSourcesCollection(testSetName, testCaseName) + "/upd/"

  /**
   * The collection an update test's source documents are stored in, with --store-update-sources. A
   * name that had characters replaced gets the hash of the original appended, so that two test
   * cases whose names differ only in those characters do not share a collection.
   */
  private def storedSourcesCollection(testSetName: TestSetName, testCaseName: TestCaseName): String = {
    val name = testSetName + "-" + testCaseName
    val sanitized = name.replaceAll("[^A-Za-z0-9._-]", "_")
    if (sanitized == name) name else sanitized + "-" + Integer.toHexString(name.hashCode)
  }

  /**
   * Stores an update test's parsed source documents in the database.
   *
   * @return each source with the path it is stored under
   */
  private def storeSources(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName,
                           parsedDocs: List[(Source, org.exist.dom.memtree.DocumentImpl)]): Either[ExistServerException, List[(Source, String)]] = {
    val collection = STORED_SOURCES_ROOT + "/" + storedSourcesCollection(testSetName, testCaseName)
    // anything left there by an earlier run whose cleanup failed must not be read as a source
    val cleared: Either[ExistServerException, List[(Source, String)]] = connection.removeCollection(collection).map(_ => List.empty)
    parsedDocs.zipWithIndex.foldLeft(cleared) {
      case (accum, ((source, doc), i)) =>
        accum.flatMap { stored =>
          val name = s"$i-${source.file.getFileName}"
          connection.storeDocument(collection, name, doc).map(_ => stored :+ (source -> (collection + "/" + name)))
        }
    }
  }

  /** Reads a stored update source afresh, by path. */
  private def readStoredDocument(connection: ExistConnection, path: String): Sequence = {
    connection.executeQuery("declare variable $path external; doc($path)", true, None, None,
        externalVariables = Seq("path" -> new StringValue(path)))
      .flatMap(_.result.leftMap(queryError => ExistServerException(new IllegalStateException(s"Could not read stored update source $path: ${queryError.errorCode}: ${queryError.message}"))))
      .fold(error => throw error.getCause, identity)
  }

  private def removeStoredSources(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName): Unit =
    removeCollectionLogged(connection, STORED_SOURCES_ROOT + "/" + storedSourcesCollection(testSetName, testCaseName))

  /**
   * Get the context sequence for the XQuery.
   *
   * @param connection          a connection to an eXist-db server.
   * @param testCase            a test-case which describes the context sequence.
   * @param resolvedEnvironment the environment resources for the test-case.
   * @return the context sequence if present, or an exception
   */
  private def getContextSequence(connection: ExistConnection)(
    testCase: TestCase,
    resolvedEnvironment: ResolvedEnvironment,
    baseUri: Option[String],
    availableDocuments: Seq[(String, Array[Byte])],
    availableCollections: Seq[(String, List[DocumentImpl])],
    availableTextResources: Seq[(String, Charset, Array[Byte])],
    externalVariables: Seq[(String, Sequence)],
    defaultCollation: Option[String]
  ): Either[ExistServerException, Option[Sequence]] = {
    testCase.environment match {
      case Some(env) if (env.name == "empty") =>
        Right(None)

      case Some(env) =>
        env.sources.find(_.role.exists(Role.isContextItem))
          .map(resolveSource(resolvedEnvironment, _))
          .map(_.flatMap(resolvedSource => SAXParser.parseXml(resolvedSource.data)).map(doc => Option(doc.asInstanceOf[Sequence])))
          .orElse(env.contextItem.map { selectExpr =>
            connection.executeQuery(
              selectExpr,
              false,
              baseUri,
              None,
              availableDocuments,
              availableCollections,
              availableTextResources,
              env.namespaces,
              externalVariables,
              env.decimalFormats,
              Seq.empty,
              false,
              defaultCollation
            ).flatMap(_.result.leftMap(queryError =>
              ExistServerException(new IllegalStateException(s"Could not evaluate context-item select '$selectExpr': ${queryError.errorCode}: ${queryError.message}"))
            )).map(Option(_))
          })
          .getOrElse(Right[ExistServerException, Option[Sequence]](Option.empty[Sequence]))

      case None => Right[ExistServerException, Option[Sequence]](Option.empty[Sequence])
    }
  }

  /**
   * Resolves a source from the environment.
   *
   * @param resolvedEnvironment the environment resources for the test-case.
   * @param source              the source to resolve from the environment.
   * @return the resolved source, or an exception.
   */
  private def resolveSource(resolvedEnvironment: ResolvedEnvironment, source: Source): Either[ExistServerException, ResolvedSource] = {
    resolvedEnvironment.resolvedSources.find(_.path == source.file)
      .map(Right[ExistServerException, ResolvedSource](_))
      .getOrElse(Left[ExistServerException, ResolvedSource](ExistServerException(new IllegalStateException(s"Could not resolve source ${source.file}"))))
  }

  /**
   * Get the dynamically available collections for the XQuery Context.
   *
   * @param connection          a connection to an eXist-db server.
   * @param testCase            a test-case which describes the dynamically available collections.
   * @param resolvedEnvironment the environment resources for the test-case.
   * @return the dynamically available collections, or an exception
   */
  private def getDynamicContextAvailableCollections(connection: ExistConnection)(testCase: TestCase, resolvedEnvironment: ResolvedEnvironment): Either[ExistServerException, List[(String, List[DocumentImpl])]] = {
    val initAccum: Either[ExistServerException, List[(String, List[DocumentImpl])]] = Right(List.empty)
    testCase.environment
      .map(env => env.collections)
      .getOrElse(List.empty)
      .foldLeft(initAccum) { case (accum, x) =>
        accum match {
          case error@Left(_) => error
          case Right(results) =>
            val initInnerAccum: Either[ExistServerException, List[DocumentImpl]] = Right(List.empty)
            x.sources.foldLeft(initInnerAccum) { case (innerAccum, y) =>
                innerAccum match {
                  case resolveError@Left(_) => resolveError
                  case Right(resolvedSources) =>
                    resolveSource(resolvedEnvironment, y)
                      .flatMap(resolveSource => SAXParser.parseXml(resolveSource.data))
                      .map(_ +: resolvedSources)

                }
              }
              .map((x.uri.getStringValue, _))
              .map(_ +: results)
        }
      }
  }

  /**
   * Get the dynamically available documents for the XQuery Context.
   *
   * @param connection          a connection to an eXist-db server.
   * @param testCase            a test-case which describes the dynamically available documents.
   * @param resolvedEnvironment the environment resources for the test-case.
   * @return the dynamically available documents, or an exception
   */
  private def getDynamicContextAvailableDocuments(@unused connection: ExistConnection)(testCase: TestCase, resolvedEnvironment: ResolvedEnvironment): Either[ExistServerException, List[(String, Array[Byte])]] = {
    val initAccum: Either[ExistServerException, List[(String, Array[Byte])]] = Right(List.empty)
    testCase.environment
      // a source with a uri is retrievable via fn:doc even when it also fills a role,
      // e.g. fn-transform-20 binds $staticbaseuri and resolves it by stylesheet-location
      .map(env => env.sources.filter(_.uri.nonEmpty))
      .getOrElse(List.empty)
      .foldLeft(initAccum) { case (accum, x) =>
        accum match {
          case error@Left(_) => error
          case Right(results) =>
            x.uri
              .flatMap(uri => resolvedEnvironment.resolvedSources.find(_.path == x.file)
                .map(resolvedSource => (uri, resolvedSource.data))
              )
              .map(result => Right(result +: results))
              .getOrElse(Left(ExistServerException(new IllegalStateException(s"Could not resolve source ${x.file}"))))
        }
      }
  }

  /**
   * Get the dynamically available text resources for the XQuery Context.
   *
   * @param connection          a connection to an eXist-db server.
   * @param testCase            a test-case which describes the dynamically text resources.
   * @param resolvedEnvironment the environment resources for the test-case.
   * @return the dynamically available text resources, or an exception
   */
  private def getDynamicContextAvailableTextResources(@unused connection: ExistConnection)(testCase: TestCase, resolvedEnvironment: ResolvedEnvironment): Either[ExistServerException, List[(String, Charset, Array[Byte])]] = {
    def resolveCharset(encoding: Option[String]): Either[ExistServerException, Charset] = {
      Either.catchNonFatal(encoding.map(Charset.forName).getOrElse(UTF_8))
        .leftMap(ExistServerException(_))
    }

    val initAccum: Either[ExistServerException, List[(String, Charset, Array[Byte])]] = Right(List.empty)
    testCase.environment
      .map(env => env.resources)
      .getOrElse(List.empty)
      .foldLeft(initAccum) { case (accum, x) =>
        accum match {
          case error@Left(_) => error
          case Right(results) =>
            resolvedEnvironment.resolvedResources.find(_.path == x.file)
              .map(resolvedResource => resolveCharset(x.encoding).map(charset => (x.uri, charset, resolvedResource.data)))
              .map(_.map(result => result +: results))
              .getOrElse(Left(ExistServerException(new IllegalStateException(s"Could not resolve resource ${x.file} with encoding ${x.encoding.getOrElse("UTF-8")}"))))
        }
      }
  }

  /**
   * Evaluates the test environment's {@code <param>} declarations, which bind external variables.
   *
   * @param connection a connection to an eXist-db server.
   * @param testCase   a test-case whose environment declares the params.
   * @return each param's name and value, or an exception
   */
  private def getParams(connection: ExistConnection)(testCase: TestCase): Either[ExistServerException, List[(String, Sequence)]] = {
    def variableSelectToSequence(`type`: Int, select: Option[String]): Either[ExistServerException, Sequence] = {
      select match {
        case None =>
          Right(Sequence.EMPTY_SEQUENCE)

        case Some(selectExpr) =>
          `type` match {
            case Type.EMPTY_SEQUENCE =>
              Right(Sequence.EMPTY_SEQUENCE)

            case _ =>
              connection.executeQuery(selectExpr, false, None, None)
                .flatMap(_.result.leftMap(queryError => ExistServerException(new IllegalStateException(s"Could not calculate param select: ${queryError.errorCode}: ${queryError.message}"))))
          }
      }
    }

    val initAccum: Either[ExistServerException, List[(String, Sequence)]] = Right(List.empty)

    testCase.environment
      .map(env => env.params.map(param => (param.name, param.as.map(Type.getType).getOrElse(Type.ANY_TYPE), param.select)))
      .getOrElse(List.empty)
      .foldLeft(initAccum) { case (accum, (name, typ, select)) =>
        accum match {
          case error@Left(_) => error
          case Right(results) =>
            variableSelectToSequence(typ, select)
              .map(seq => (name, seq))
              .map(result => result +: results)
        }
      }
  }

  /**
   * Get the external variable declarations for the XQuery Context.
   *
   * @param connection          a connection to an eXist-db server.
   * @param testCase            a test-case which describes the external variable declarations.
   * @param resolvedEnvironment the environment resources for the test-case.
   * @return the external variable declarations, or an exception
   */
  private def getVariableDeclarations(connection: ExistConnection)(testCase: TestCase, resolvedEnvironment: ResolvedEnvironment): Either[ExistServerException, List[(String, Sequence)]] = {

    def getDocuments(): Either[ExistServerException, List[(String, Sequence)]] = {
      val initAccum: Either[ExistServerException, List[(String, Sequence)]] = Right(List.empty)
      testCase.environment
        .map(env => env.sources.filter(source => source.role.filter(_.isInstanceOf[ExternalVariableRole]).nonEmpty))
        .getOrElse(List.empty)
        .foldLeft(initAccum) { case (accum, x) =>
          accum match {
            case error@Left(_) => error
            case Right(results) =>
              x.role
                .flatMap(role => resolvedEnvironment.resolvedSources.find(_.path == x.file)
                  .map(resolvedSource => (role, resolvedSource.data, resolvedSource.path))
                  .map { case (role, data, path) => SAXParser.parseXml(data).map(doc => {
                    // prefer the URI the test declares for the source; fall back to the
                    // location it was loaded from only when the test does not declare one
                    doc.setDocumentURI(x.uri.getOrElse(path.toUri().toString()))
                    (role.asInstanceOf[ExternalVariableRole].name, doc)
                  }
                  )
                  }
                )
                .map(_.map(result => result +: results))
                .getOrElse(Left(ExistServerException(new IllegalStateException(s"Could not resolve source ${x.file}"))))
          }
        }
    }

    getParams(connection)(testCase).flatMap(params => getDocuments().map(documents => params ++ documents))
  }

  /**
   * Evaluates a query error against the test-case's expected result assertion.
   *
   * Matches [[Error]] and [[AssertSerializationError]] (e.g. SEPM0016/SEPM0017/SEPM0019
   * raised while evaluating serialization options), directly or inside [[AnyOf]] / [[AllOf]].
   */
  private def matchQueryError(testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, maybeExpectedResult: Option[XQTSParserActor.Result], queryError: QueryError): TestResult = {
    TestCaseRunnerActor.matchQueryError(testSetName, testCaseName, compilationTime, executionTime, maybeExpectedResult, queryError)
  }

  /**
   * Processes an expected XQTS assertion to compare
   * it against the actual result of executing an XQuery.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expectedResult  the assertion which describes the expected result(s).
   * @param actualResult    the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def processAssertion(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace] = Seq.empty, assertionBaseUri: Option[String] = None, serializationProperties: Properties = new Properties())(expectedResult: XQTSParserActor.Result, actualResult: ExistServer.QueryResult): TestResult = {
    expectedResult match {
      case AllOf(assertions) =>
        allOf(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces, assertionBaseUri, serializationProperties)(assertions, actualResult)

      case AnyOf(assertions) =>
        anyOf(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces, assertionBaseUri, serializationProperties)(assertions, actualResult)

      case Not(Some(assertion)) =>
        not(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces, assertionBaseUri, serializationProperties)(assertion, actualResult)

      case Assert(xpath) =>
        assert(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces, assertionBaseUri)(xpath, actualResult)

      case AssertCount(expectedCount) =>
        assertCount(testSetName, testCaseName, compilationTime, executionTime)(expectedCount, actualResult)

      case AssertDeepEquals(expected) =>
        assertDeepEquals(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces)(expected, actualResult)

      case AssertEq(expected) =>
        assertEq(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces)(expected, actualResult)

      case AssertPermutation(expected) =>
        assertPermutation(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces)(expected, actualResult)

      case AssertSerializationError(expected) =>
        assertSerializationError(connection, testSetName, testCaseName, compilationTime, executionTime, serializationProperties)(expected, actualResult)

      case AssertStringValue(expected, normalizeSpace) =>
        assertStringValue(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces)(expected, normalizeSpace, actualResult)

      case AssertType(expectedType) =>
        assertType(testSetName, testCaseName, compilationTime, executionTime)(expectedType, actualResult)

      case AssertXml(expectedXml, ignorePrefixes, normalizeWhitespace) =>
        assertXml(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces)(expectedXml, ignorePrefixes, normalizeWhitespace, actualResult)

      case SerializationMatches(expected, flags) =>
        serializationMatches(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces, serializationProperties)(expected, flags, actualResult)

      case AssertEmpty =>
        assertEmpty(connection, testSetName, testCaseName, compilationTime, executionTime)(actualResult)

      case AssertFalse =>
        assertFalse(testSetName, testCaseName, compilationTime, executionTime)(actualResult)

      case AssertTrue =>
        assertTrue(testSetName, testCaseName, compilationTime, executionTime)(actualResult)

      case AssertInspect =>
        // "Inspect" comparison: cannot automatically verify, always passes
        PassResult(testSetName, testCaseName, compilationTime, executionTime)

      case Error(expected) =>
        FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"error: expected='$expected', but no error was raised")

      case _ =>
        ErrorResult(testSetName, testCaseName, compilationTime, executionTime, new IllegalStateException(s"Unknown defined result assertion: ${expectedResult}"))
    }
  }

  /**
   * Handles the XQTS {@code all-of} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param assertions      the assertions that make up the {@code all-of} assertion.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def allOf(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace], assertionBaseUri: Option[String], serializationProperties: Properties)(assertions: List[XQTSParserActor.Result], actual: ExistServer.QueryResult): TestResult = {
    val problem: Option[Either[ErrorResult, FailureResult]] = assertions.foldLeft(Option.empty[Either[ErrorResult, FailureResult]]) { case (failed, assertion) =>
      if (failed.nonEmpty) {
        failed
      } else {
        processAssertion(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces, assertionBaseUri, serializationProperties)(assertion, actual) match {
          case error: ErrorResult =>
            Some(Left(error))
          case failure: FailureResult =>
            Some(Right(failure))
          case _: PassResult =>
            None
          case _: AssumptionFailedResult =>
            throw new IllegalStateException("Assumption should have already been evaluated")
        }
      }
    }

    problem.map(e => e.fold(_.asInstanceOf[TestResult], _.asInstanceOf[TestResult]))
      .getOrElse(PassResult(testSetName, testCaseName, compilationTime, executionTime))
  }

  /**
   * Handles the XQTS {@code any-of} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param assertions      the assertions that make up the {@code any-of} assertion.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def anyOf(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace], assertionBaseUri: Option[String], serializationProperties: Properties)(assertions: List[XQTSParserActor.Result], actual: ExistServer.QueryResult): TestResult = {
    def passOrFails(): Either[Seq[Either[ErrorResult, FailureResult]], PassResult] = {
      val accum = Either.left[Seq[Either[ErrorResult, FailureResult]], PassResult](Seq.empty[Either[ErrorResult, FailureResult]])
      assertions.foldLeft(accum) { case (results, assertion) =>
        results match {
          case passed@Right(_) =>
            passed // if we have passed one, we don't need to evaluate any more assertions

          case errors@Left(_) =>
            // evaluate the next assertion
            processAssertion(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces, assertionBaseUri, serializationProperties)(assertion, actual) match {
              case pass: PassResult =>
                Right(pass)

              case failure: FailureResult =>
                errors.leftMap(_ :+ Right(failure))

              case error: ErrorResult =>
                errors.leftMap(_ :+ Left(error))

              case _: AssumptionFailedResult =>
                throw new IllegalStateException("Assumption should have already been evaluated")
            }
        }
      }
    }

    passOrFails()
      .map(_.asInstanceOf[TestResult])
      .leftMap(errors => FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"anyOf: expected='$assertions', actual='${connection.sequenceToStringAdaptive(actual)}', results=('${errors.map(_.fold(_.t.getMessage, _.reason)).mkString("', '")}')"))
      .leftMap(_.asInstanceOf[TestResult])
      .merge
  }

  /**
   * Handles the XQTS {@code not} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param assertion       the assertion to negate from within the {@code not} assertion.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def not(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace], assertionBaseUri: Option[String], serializationProperties: Properties)(assertion: XQTSParserActor.Result, actual: ExistServer.QueryResult): TestResult = {
    val result = processAssertion(connection, testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces, assertionBaseUri, serializationProperties)(assertion, actual)
    result match {
      case PassResult(_, _, _, _) =>
        FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"not assertion negated a pass result for: $assertion on result: $actual")
      case FailureResult(_, _, _, _, _) =>
        PassResult(testSetName, testCaseName, compilationTime, executionTime)
      case otherResult =>
        otherResult
    }
  }

  /**
   * Handles the XQTS {@code assert} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param xpath           the xpath to assert.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assert(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace] = Seq.empty, assertionBaseUri: Option[String] = None)(xpath: String, actual: ExistServer.QueryResult): TestResult = {
    // Set context item only for single-item results (e.g., maps from parse-csv).
    // Multi-item sequences (e.g., from csv-to-arrays) would cause the xpath to run per-item.
    val contextForAssert = if (actual.getItemCount == 1) Some(actual) else None
    executeQueryWith$Result(connection, xpath, true, contextForAssert, actual, assertionNamespaces, assertionBaseUri) match {
      case Left(existServerException) =>
        ErrorResult(testSetName, testCaseName, compilationTime + existServerException.compilationTime, executionTime + existServerException.executionTime, existServerException)

      case Right(Result(Left(queryError), errCompilationTime, errExecutionTime)) =>
        // A query error during assertion evaluation means the assertion failed (e.g., type
        // mismatch comparing result to expected value), not that the runner itself errored.
        FailureResult(testSetName, testCaseName, compilationTime + errCompilationTime, executionTime + errExecutionTime, s"assert: expected='$xpath' raised ${queryError.errorCode}: ${queryError.message}")

      case Right(Result(Right(actualQueryResult), resCompilationTime, resExecutionTime)) =>
        val totalCompilationTime = compilationTime + resCompilationTime
        val totalExecutionTime = executionTime + resExecutionTime
        if (actualQueryResult.effectiveBooleanValue()) {
          PassResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime)
        } else {
          FailureResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime, s"assert: expected='$xpath', actual='${connection.sequenceToStringAdaptive(actual)}'")
        }
    }
  }

  /**
   * Handles the XQTS {@code assert-count} assertion.
   *
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expected        the expected count of results.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertCount(testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime)(expected: Int, actual: ExistServer.QueryResult): TestResult = {
    val actualCount = actual.getItemCount
    if (expected == actualCount) {
      PassResult(testSetName, testCaseName, compilationTime, executionTime)
    } else {
      FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"assert-count: expected=$expected, actual=$actualCount")
    }
  }

  /**
   * Handles the XQTS {@code assert-deep-eq} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expected        the expected sequence of results to assert.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertDeepEquals(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace] = Seq.empty)(expected: String, actual: ExistServer.QueryResult): TestResult = {
    val deepEqualQuery =
      s"""
         | declare variable $$result external;
         |
         | deep-equal(($expected), $$result)
         |""".stripMargin
    executeQueryWith$Result(connection, deepEqualQuery, true, None, actual, assertionNamespaces) match {
      case Left(existServerException) =>
        ErrorResult(testSetName, testCaseName, compilationTime + existServerException.compilationTime, executionTime + existServerException.executionTime, existServerException)

      case Right(Result(Left(queryError), errCompilationTime, errExecutionTime)) =>
        FailureResult(testSetName, testCaseName, compilationTime + errCompilationTime, executionTime + errExecutionTime, s"assert-deep-eq: expected='$expected' raised ${queryError.errorCode}: ${queryError.message}")

      case Right(Result(Right(actualQueryResult), resCompilationTime, resExecutionTime)) =>
        val totalCompilationTime = compilationTime + resCompilationTime
        val totalExecutionTime = executionTime + resExecutionTime
        if (actualQueryResult.getItemCount == 1
          && actualQueryResult.itemAt(0).isInstanceOf[BooleanValue]
          && actualQueryResult.itemAt(0).asInstanceOf[BooleanValue].effectiveBooleanValue()) {
          PassResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime)
        } else {
          FailureResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime, s"assert-deep-eq: expected='$expected', actual='${connection.sequenceToStringAdaptive(actual)}'")
        }
    }
  }

  /**
   * Handles the XQTS {@code assert-eq} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expected        an XPath which describes that expected result is {@code eq} to the actual result.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertEq(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace] = Seq.empty)(expected: String, actual: ExistServer.QueryResult): TestResult = {
    val eqQuery =
      s"""
         | declare variable $$result external;
         |
         | $expected eq $$result
         |""".stripMargin
    executeQueryWith$Result(connection, eqQuery, false, None, actual, assertionNamespaces) match {
      case Left(existServerException) =>
        ErrorResult(testSetName, testCaseName, compilationTime + existServerException.compilationTime, executionTime + existServerException.executionTime, existServerException)

      case Right(Result(Left(queryError), errCompilationTime, errExecutionTime)) =>
        FailureResult(testSetName, testCaseName, compilationTime + errCompilationTime, executionTime + errExecutionTime, s"assert-eq: expected='$expected' raised ${queryError.errorCode}: ${queryError.message}")

      case Right(Result(Right(actualQueryResult), resCompilationTime, resExecutionTime)) =>
        val totalCompilationTime = compilationTime + resCompilationTime
        val totalExecutionTime = executionTime + resExecutionTime
        if (actualQueryResult.getItemCount == 1
          && actualQueryResult.itemAt(0).isInstanceOf[BooleanValue]
          && actualQueryResult.itemAt(0).asInstanceOf[BooleanValue].getValue) {
          PassResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime)
        } else {
          FailureResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime, s"assert-eq: expected='$expected', actual='${connection.sequenceToStringAdaptive(actual)}'")
        }
    }
  }

  /**
   * Handles the XQTS {@code assert-permutation} assertion.
   *
   * This is very similar to {@code assert-deep-eq},
   * but we sort both the expected and actual results
   * into the same order first, so that we can
   * ignore permutations.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expected        the expected sequence of results to assert.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertPermutation(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace] = Seq.empty)(expected: String, actual: ExistServer.QueryResult): TestResult = {
    val expectedQuery =
      s"""
         | declare variable $$result external;
         |
         | declare function local:xdm-type($$value as item()?) as xs:QName? {
         |   typeswitch($$value)
         |     case array(*) return xs:QName("array")
         |     case map(*) return xs:QName("map")
         |     case function(*) return xs:QName("function")
         |     case document-node() return xs:QName("document")
         |     case element() return xs:QName("element")
         |     case attribute() return xs:QName("attribute")
         |     case comment() return xs:QName("comment")
         |     case processing-instruction() return xs:QName("processing-instruction")
         |     case text() return xs:QName("text")
         |     case xs:untypedAtomic return xs:QName('xs:untypedAtomic')
         |     case xs:anyURI return xs:QName('xs:anyURI')
         |     case xs:ENTITY return xs:QName('xs:ENTITY')
         |     case xs:ID return xs:QName('xs:ID')
         |     case xs:NMTOKEN return xs:QName('xs:NMTOKEN')
         |     case xs:language return xs:QName('xs:language')
         |     case xs:NCName return xs:QName('xs:NCName')
         |     case xs:Name return xs:QName('xs:Name')
         |     case xs:token return xs:QName('xs:token')
         |     case xs:normalizedString return xs:QName('xs:normalizedString')
         |     case xs:string return xs:QName('xs:string')
         |     case xs:QName return xs:QName('xs:QName')
         |     case xs:boolean return xs:QName('xs:boolean')
         |     case xs:base64Binary return xs:QName('xs:base64Binary')
         |     case xs:hexBinary return xs:QName('xs:hexBinary')
         |     case xs:byte return xs:QName('xs:byte')
         |     case xs:short return xs:QName('xs:short')
         |     case xs:int return xs:QName('xs:int')
         |     case xs:long return xs:QName('xs:long')
         |     case xs:unsignedByte return xs:QName('xs:unsignedByte')
         |     case xs:unsignedShort return xs:QName('xs:unsignedShort')
         |     case xs:unsignedInt return xs:QName('xs:unsignedInt')
         |     case xs:unsignedLong return xs:QName('xs:unsignedLong')
         |     case xs:positiveInteger return xs:QName('xs:positiveInteger')
         |     case xs:nonNegativeInteger return xs:QName('xs:nonNegativeInteger')
         |     case xs:negativeInteger return xs:QName('xs:negativeInteger')
         |     case xs:nonPositiveInteger return xs:QName('xs:nonPositiveInteger')
         |     case xs:integer return xs:QName('xs:integer')
         |     case xs:decimal return xs:QName('xs:decimal')
         |     case xs:float return xs:QName('xs:float')
         |     case xs:double return xs:QName('xs:double')
         |     case xs:date return xs:QName('xs:date')
         |     case xs:time return xs:QName('xs:time')
         |     case xs:dateTime return xs:QName('xs:dateTime')
         |     case xs:dayTimeDuration return xs:QName('xs:dayTimeDuration')
         |     case xs:yearMonthDuration return xs:QName('xs:yearMonthDuration')
         |     case xs:duration return xs:QName('xs:duration')
         |     case xs:gMonth return xs:QName('xs:gMonth')
         |     case xs:gYear return xs:QName('xs:gYear')
         |     case xs:gYearMonth return xs:QName('xs:gYearMonth')
         |     case xs:gDay return xs:QName('xs:gDay')
         |     case xs:gMonthDay return xs:QName('xs:gMonthDay')
         |     default return ()
         | };
         |
         | let $$sort-key-fun := function($$key) {
         |   local:xdm-type($$key) || "::" || fn:data($$key)
         | }
         | return
         |   fn:deep-equal(fn:sort(($expected), (), $$sort-key-fun), fn:sort($$result, (), $$sort-key-fun))
         |""".stripMargin
    executeQueryWith$Result(connection, expectedQuery, true, None, actual, assertionNamespaces) match {
      case Left(existServerException) =>
        ErrorResult(testSetName, testCaseName, compilationTime + existServerException.compilationTime, executionTime + existServerException.executionTime, existServerException)

      case Right(Result(Left(queryError), errCompilationTime, errExecutionTime)) =>
        FailureResult(testSetName, testCaseName, compilationTime + errCompilationTime, executionTime + errExecutionTime, s"assert-permutation raised ${queryError.errorCode}: ${queryError.message}")

      case Right(Result(Right(actualQueryResult), resCompilationTime, resExecutionTime)) =>
        val totalCompilationTime = compilationTime + resCompilationTime
        val totalExecutionTime = executionTime + resExecutionTime
        if (actualQueryResult.getItemCount == 1
          && actualQueryResult.itemAt(0).isInstanceOf[BooleanValue]
          && actualQueryResult.itemAt(0).asInstanceOf[BooleanValue].effectiveBooleanValue()) {
          PassResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime)
        } else {
          FailureResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime, s"assert-permutation: expected='$expected', actual='${connection.sequenceToStringAdaptive(actual)}'")
        }
    }
  }

  /**
   * Handles the XQTS {@code assert-serialization-error} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expected        the expected XQuery Error code.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertSerializationError(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, serializationProperties: Properties)(expected: String, actual: ExistServer.QueryResult): TestResult = {
    TestCaseRunnerActor.evaluateAssertSerializationError(connection, AssertionContext(testSetName, testCaseName, compilationTime, executionTime, serializationProperties = serializationProperties), expected, actual)
  }

  /**
   * Handles the XQTS {@code assert-empty} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertEmpty(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime)(actual: ExistServer.QueryResult): TestResult = {
    if (actual.isEmpty) {
      PassResult(testSetName, testCaseName, compilationTime, executionTime)
    } else {
      FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"assert-empty: actual='${connection.sequenceToStringAdaptive(actual)}'")
    }
  }

  /**
   * Handles the XQTS {@code assert-false} assertion.
   *
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertFalse(testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime)(actual: ExistServer.QueryResult): TestResult = {
    if (actual.getItemCount == 1
      && actual.itemAt(0).getType == Type.BOOLEAN
      && actual.itemAt(0).asInstanceOf[BooleanValue].getValue == false) {
      PassResult(testSetName, testCaseName, compilationTime, executionTime)
    } else {
      FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"assert-false: actual='$actual'")
    }
  }

  /**
   * Handles the XQTS {@code assert-true} assertion.
   *
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertTrue(testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime)(actual: ExistServer.QueryResult): TestResult = {
    if (actual.getItemCount == 1
      && actual.itemAt(0).getType == Type.BOOLEAN
      && actual.itemAt(0).asInstanceOf[BooleanValue].getValue == true) {
      PassResult(testSetName, testCaseName, compilationTime, executionTime)
    } else {
      FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"assert-true: actual='$actual'")
    }
  }

  /**
   * Handles the XQTS {@code assert-string-value} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expected        the expected string value result of the XQuery.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertStringValue(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace] = Seq.empty)(expected: String, normalizeSpace: Boolean, actual: ExistServer.QueryResult): TestResult = {
    if (normalizeSpace) {
      // normalize the expected
      executeQueryWith$Result(connection, QUERY_NORMALIZED_SPACE, true, None, new StringValue(expected), assertionNamespaces) match {
        case Left(existServerException) =>
          ErrorResult(testSetName, testCaseName, compilationTime + existServerException.compilationTime, executionTime + existServerException.executionTime, existServerException)

        case Right(Result(Left(queryError), errExpectedCompilationTime, errExpectedExecutionTime)) =>
          ErrorResult(testSetName, testCaseName, compilationTime + errExpectedCompilationTime, executionTime + errExpectedExecutionTime, new IllegalStateException(s"Error whilst normalizing expected value: ${queryError.errorCode}: ${queryError.message}"))

        case Right(Result(Right(expectedQueryResult), expectedQueryCompilationTime, expectedQueryExecutionTime)) =>
          // get the actual string value and normalize
          executeQueryWith$Result(connection, QUERY_ASSERT_STRING_VALUE_NORMALIZED_SPACE, true, None, actual, assertionNamespaces) match {
            case Left(existServerException) =>
              ErrorResult(testSetName, testCaseName, compilationTime + expectedQueryCompilationTime + existServerException.compilationTime, executionTime + expectedQueryExecutionTime + existServerException.executionTime, existServerException)

            case Right(Result(Left(queryError), errActualCompilationTime, errActualExecutionTime)) =>
              ErrorResult(testSetName, testCaseName, compilationTime + expectedQueryCompilationTime + errActualCompilationTime, executionTime + expectedQueryExecutionTime + errActualExecutionTime, new IllegalStateException(s"Error whilst processing and normalizing actual value: ${queryError.errorCode}: ${queryError.message}"))

            case Right(Result(Right(actualQueryResult), actualQueryCompilationTime, actualQueryExecutionTime)) =>

              val stringExpected: String = expectedQueryResult.asInstanceOf[StringValue].getStringValue()
              val stringActual: String = actualQueryResult.asInstanceOf[StringValue].getStringValue()
              val totalCompilationTime = compilationTime + expectedQueryCompilationTime + actualQueryCompilationTime
              val totalExecutionTime = executionTime + expectedQueryExecutionTime + actualQueryExecutionTime

              if (stringActual == stringExpected) {
                PassResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime)
              } else {
                FailureResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime, s"assert-string-value: expected='$stringExpected', actual='$stringActual'")
              }
          }
      }

    } else {
      // get the actual string value
      executeQueryWith$Result(connection, QUERY_ASSERT_STRING_VALUE, true, None, actual, assertionNamespaces) match {
        case Left(existServerException) =>
          ErrorResult(testSetName, testCaseName, compilationTime + existServerException.compilationTime, executionTime + existServerException.executionTime, existServerException)

        case Right(Result(Left(queryError), errCompilationTime, errExecutionTime)) =>
          ErrorResult(testSetName, testCaseName, compilationTime + errCompilationTime, executionTime + errExecutionTime, new IllegalStateException(s"Error whilst processing and normalizing actual value: ${queryError.errorCode}: ${queryError.message}"))

        case Right(Result(Right(actualQueryResult), actualQueryCompilationTime, actualQueryExecutionTime)) =>
          val stringActual: String = actualQueryResult.asInstanceOf[StringValue].getStringValue()
          val totalCompilationTime = compilationTime + actualQueryCompilationTime
          val totalExecutionTime = executionTime + actualQueryExecutionTime

          if (stringActual == expected) {
            PassResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime)
          } else {
            FailureResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime, s"assert-string-value: expected='$expected', actual='$stringActual'")
          }
      }
    }
  }

  /**
   * Handles the XQTS {@code assert-type} assertion.
   *
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expectedType    the XQTS description of the expected XDM type.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertType(testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime)(expectedType: String, actual: ExistServer.QueryResult): TestResult = {
    def getTypes(seq: Sequence): Seq[Int] = {
      for (i <- (0 until seq.getItemCount))
        yield seq.itemAt(i).getType
    }

    def matchType(expectedType: ExistTypeDescription, actualTypes: Seq[Int]): Boolean = {
      if (expectedType.hasParameterTypes) {
        logger.warn("assert-type has parameter types, but eXist-db does not correctly support parameter types. Ignoring parameter types. NOTE: this may lead to false positives in test results!")
      }
      expectedType match {
        case WildcardExistTypeDescription =>
          true
        case ExplicitExistTypeDescription(expectedBaseType, _, _) =>
          actualTypes.filterNot(Type.subTypeOf(_, expectedBaseType)).isEmpty
      }
    }

    Either.catchNonFatal(AssertTypeParser.parse(expectedType)).map(_.map(_.asExistTypeDescription)) match {
      case Left(t) => ErrorResult(testSetName, testCaseName, compilationTime, executionTime, t)
      case Right(Failure(t)) => ErrorResult(testSetName, testCaseName, compilationTime, executionTime, t)

      // query result returned an empty sequence
      case Right(Success(expectedType)) if (actual.isEmpty) =>
        if (expectedType.matchesEmptySequence) {
          // OK, we expected empty-sequence() or a ?/* cardinality
          PassResult(testSetName, testCaseName, compilationTime, executionTime)
        } else {
          // NOT OK, we expected something else
          FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"assert-type: expected=$expectedType, actual=empty-sequence()")
        }

      // query result returned a non-empty sequence
      case Right(Success(expectedType)) =>
        val actualTypes = getTypes(actual)
        if (expectedType.matchesCardinality(actualTypes.size)) {
          if (matchType(expectedType, actualTypes)) {
            // OK, all types in the sequence matched
            PassResult(testSetName, testCaseName, compilationTime, executionTime)
          } else {
            // NOT OK, one or more types did not match
            FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"assert-type: type did not match, expected=$expectedType, actual=${actualTypes.map(Type.getTypeName(_)).mkString}")
          }
        } else {
          // NOT OK, cardinality of type did not match
          FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"assert-type: cardinality did not match, expected=$expectedType, actual=${actualTypes.map(Type.getTypeName(_)).mkString}")
        }
    }
  }

  /**
   * Handles the XQTS {@code assert-xml} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expectedXml     the XML that is expected as the result of the XQuery.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def assertXml(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace] = Seq.empty)(expectedXml: Either[String, Path], ignorePrefixes: Boolean, normalizeWhitespace: Boolean, actual: ExistServer.QueryResult): TestResult = {
    expectedXml.map(readTextFile(_)).fold(Right(_), r => r) match {
      case Left(t) =>
        ErrorResult(testSetName, testCaseName, compilationTime, executionTime, t)

      case Right(expectedXmlStr) =>
        // Trim leading/trailing whitespace from expected XML — test catalog CDATA often
        // has formatting newlines (e.g., after </result> before ]]>) that would become
        // spurious text nodes inside the ignorable-wrapper, causing child count mismatches.
        val trimmedExpectedXmlStr = expectedXmlStr.trim

        SAXParser.parseXml(s"<$IGNORABLE_WRAPPER_ELEM_NAME>$trimmedExpectedXmlStr</$IGNORABLE_WRAPPER_ELEM_NAME>".getBytes(UTF_8)) match {
          case Left(e: ExistServerException) =>
            ErrorResult(testSetName, testCaseName, compilationTime, executionTime, e)

          case Right(expectedXmlDoc) =>
            /*
            We first have to serialize the expectedXml just as XQuery would do with
            serialization parameters: method="xml" indent="no" omit-xml-declaration="yes"
            */
            val expectedQuery =
              s"""
                 | $QUERY_DEFAULT_SERIALIZATION
                 |
                 | declare variable $$expected as document-node(element($IGNORABLE_WRAPPER_ELEM_NAME)) external;
                 |
                 | fn:serialize($$expected/$IGNORABLE_WRAPPER_ELEM_NAME/child::node(), $$local:default-serialization)
                 |""".stripMargin

            connection.executeQuery(expectedQuery, true, None, None, Seq.empty, Seq.empty, Seq.empty, Seq.empty, externalVariables = Seq(EXPECTED_VARIABLE_NAME -> expectedXmlDoc)) match {
              case Left(existServerException) =>
                ErrorResult(testSetName, testCaseName, compilationTime + existServerException.compilationTime, executionTime + existServerException.executionTime, existServerException)

              case Right(Result(Left(queryError), errExpectedCompilationTime, errExpectedExecutionTime)) =>
                ErrorResult(testSetName, testCaseName, compilationTime + errExpectedCompilationTime, executionTime + errExpectedExecutionTime, new IllegalStateException(s"Error whilst executing XQuery for serializing expected value: ${queryError.errorCode}: ${queryError.message}"))

              case Right(Result(Right(expectedQueryResult), expectedQueryCompilationTime, expectedQueryExecutionTime)) if (!allAreStrings(expectedQueryResult)) =>
                ErrorResult(testSetName, testCaseName, compilationTime + expectedQueryCompilationTime, executionTime + expectedQueryExecutionTime, new IllegalStateException(s"Test case did not define nodes in assert-xml, expected (after serialization) was: ${connection.sequenceToStringAdaptive(expectedQueryResult)}"))

              case Right(Result(Right(expectedQueryResult), expectedQueryCompilationTime, expectedQueryExecutionTime)) =>
                /*
                Next we have to serialize the actual xml in the same way as the expectedXml
                */
                executeQueryWith$Result(connection, QUERY_ASSERT_XML_SERIALIZATION, true, None, actual, assertionNamespaces) match {
                  case Left(existServerException) =>
                    ErrorResult(testSetName, testCaseName, compilationTime + expectedQueryCompilationTime + existServerException.compilationTime, executionTime + expectedQueryExecutionTime + existServerException.executionTime, existServerException)

                  case Right(Result(Left(queryError), errActualCompilationTime, errActualExecutionTime)) =>
                    ErrorResult(testSetName, testCaseName, compilationTime + expectedQueryCompilationTime + errActualCompilationTime, executionTime + expectedQueryExecutionTime + errActualExecutionTime, new IllegalStateException(s"Error whilst XQuery serializing actual value: ${queryError.errorCode}: ${queryError.message}"))

                  case Right(Result(Right(actualQueryResult), actualQueryCompilationTime, actualQueryExecutionTime)) if (!allAreStrings(actualQueryResult)) =>
                    ErrorResult(testSetName, testCaseName, compilationTime + expectedQueryCompilationTime + actualQueryCompilationTime, expectedQueryExecutionTime + actualQueryExecutionTime, new IllegalStateException(s"Test case did not produce nodes in assert-xml, actual (after serialization) was: ${connection.sequenceToStringAdaptive(actualQueryResult)}"))

                  case Right(Result(Right(actualQueryResult), actualQueryCompilationTime, actualQueryExecutionTime)) =>
                    val totalCompilationTime = compilationTime + expectedQueryCompilationTime + actualQueryCompilationTime
                    val totalExecutionTime = executionTime + expectedQueryExecutionTime + actualQueryExecutionTime

                    try {
                      val strActualResult = actualQueryResult.itemAt(0).asInstanceOf[StringValue].getStringValue();

                      val itemIdxs = (0 until expectedQueryResult.getItemCount)
                      val differences: Either[XMLUnitException, Seq[String]] = itemIdxs.foldLeft(Either.right[XMLUnitException, Seq[String]](Seq.empty[String]))((accum, itemIdx) => {
                        accum match {
                          // if we have an error don't process anything else, just perpetuate the error
                          case error@Left(_) =>
                            error

                          case current@Right(results) =>
                            val strExpectedResult = expectedQueryResult.itemAt(itemIdx).asInstanceOf[StringValue].getStringValue
                            val differences = XmlAssertComparison.findDifferences(strExpectedResult, strActualResult, normalizeWhitespace, ignorePrefixes, ignorableWrapperComparisonFormatter)
                            differences match {
                              // if we have an error don't process anything else, just perpetuate the error
                              case Left(diffError) =>
                                Left(diffError)

                              case Right(Some(result)) =>
                                Right(results :+ result)

                              case Right(None) =>
                                current
                            }
                        }
                      })

                      differences match {
                        case Left(diffError) =>
                          ErrorResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime, diffError)

                        case Right(results) if results.isEmpty =>
                          PassResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime)

                        case Right(results) =>
                          FailureResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime, s"assert-xml: differences='${results.mkString(". ")}")
                      }
                    } catch {
                      // TODO(AR) temp try/catch for NPE due to a problem with XmlDiff and eXist-db's DOM(s)?
                      case npe: NullPointerException =>
                        ErrorResult(testSetName, testCaseName, totalCompilationTime, totalExecutionTime, npe)
                    }
                }
            }
        }
    }
  }

  /**
   * Handles the XQTS {@code serialization-matches} assertion.
   *
   * @param connection      a connection to an eXist-db server.
   * @param testSetName     the name of the test-set of which the test-case is a part.
   * @param testCaseName    the name of the test-case which was executed.
   * @param compilationTime the time taken to compile the XQuery.
   * @param executionTime   the time taken to execute the XQuery.
   * @param expected        the regular expression that should match the serialialized result of the XQuery.
   * @param actual          the actual result from executing the XQuery.
   * @return the test result from processing the assertion.
   */
  private def serializationMatches(connection: ExistConnection, testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, assertionNamespaces: Seq[Namespace], serializationProperties: Properties)(expected: Either[String, Path], flags: Option[String], actual: ExistServer.QueryResult): TestResult = {
    expected.map(readTextFile(_)).fold(Right(_), r => r) match {
      case Left(t) =>
        ErrorResult(testSetName, testCaseName, compilationTime, executionTime, t)

      case Right(expectedRegexStr) =>
        TestCaseRunnerActor.evaluateSerializationMatches(connection, AssertionContext(testSetName, testCaseName, compilationTime, executionTime, assertionNamespaces, serializationProperties), expectedRegexStr, flags, actual)
    }
  }

  /**
   * Returns true if all items in the sequence are Nodes.
   *
   * @param sequence the sequence to test.
   * @return true if all sequence items are nodes, false otherwise.
   */
  @unused
  private def allAreNodes(sequence: Sequence): Boolean = {
    val types = for (i <- (0 until sequence.getItemCount))
      yield sequence.itemAt(i).getType
    types.filterNot(Type.subTypeOf(_, Type.NODE)).isEmpty
  }

  /**
   * Returns true if all items in the sequence are Strings.
   *
   * @param sequence the sequence to test.
   * @return true if all sequence items are strings, false otherwise.
   */
  private def allAreStrings(sequence: Sequence): Boolean = {
    val types = for (i <- (0 until sequence.getItemCount))
      yield sequence.itemAt(i).getType
    types.filterNot(Type.subTypeOf(_, Type.STRING)).isEmpty
  }

  /**
   * Reads the content of a text file.
   *
   * NOTE: this function does not use any caching, and
   * should only be used where resources will not be used
   * repeatedly. If you want caching, you should instead
   * use the [[CommonResourceCacheActor]].
   *
   * @param path    the path to the file.
   * @param charset the character encoding of the file; Defaults to UTF-8.
   * @return the content of the file as a string, or an exception.
   */
  private def readTextFile(path: Path, charset: Charset = UTF_8): Either[IOException, String] = {
    val fileIO = IO.blocking {
      Either.catchOnly[IOException](new String(Files.readAllBytes(path), charset))
    }

    implicit val runtime = IORuntime.global
    fileIO.unsafeRunSync()
  }

  /**
   * Executes an XQuery where the external
   * variable <pre>$result</pre> is bound to a provided
   * sequence (typically the result of a previous
   * query execution).
   *
   * @param connection      a connection to an eXist-db server.
   * @param query           the XQuery to execute.
   * @param cacheCompiled   true if the compiled form of the XQuery should be cached.
   * @param contextSequence an optional context sequence for the XQuery to operate on.
   * @param $result         the sequence to be bound to the  <pre>$result</pre>  variable.
   * @return the result or executing the query, or an exception.
   */
  private def executeQueryWith$Result(connection: ExistConnection, query: String, cacheCompiled: Boolean, contextSequence: Option[Sequence], $result: Sequence, namespaces: Seq[Namespace] = Seq.empty, baseUri: Option[String] = None) = {
    connection.executeQuery(query, cacheCompiled, baseUri, contextSequence, Seq.empty, Seq.empty, Seq.empty, namespaces, Seq(RESULT_VARIABLE_NAME -> $result))
  }

  /**
   * Formats a failure message.
   *
   * @param connection     a connection to an eXist-db server; Used for serialization of the actual results.
   * @param expectedResult the expected result.
   * @param actual         the actual result.
   * @return the formatted failure message.
   */
  private def failureMessage(connection: ExistConnection)(expectedResult: XQTSParserActor.Result, actual: ExistServer.QueryResult): String = {
    try {
      s"Expected: '$expectedResult', but query returned: '${connection.sequenceToStringAdaptive(actual)}'"
    } catch {
      // TODO(AR) temp try/catch for NPE due to a problem with OrderedValueSequence.toString
      case npe: NullPointerException =>
        npe.toString
    }
  }
}

object TestCaseRunnerActor {
  private val logger = Logger(TestCaseRunnerActor.getClass)

  private[runner] def requiresXPath1Compatibility(dependencies: Seq[Dependency]): Boolean = {
    dependencies.exists(d =>
      d.`type` == DependencyType.Feature &&
        d.value == Feature.XPath_1_0_Compatibility.xqtsName &&
        d.satisfied
    )
  }

  case class RunTestCase(testSetRef: TestSetRef, testCase: TestCase, manager: ActorRef)

  private case class RunTestCaseInternal(runTestCase: RunTestCase, resolvedEnvironment: ResolvedEnvironment)

  /**
   * The result of executing an XQTS test-case.
   */
  sealed trait TestResult {
    def testSet: String

    def testCase: String

    def compilationTime: CompilationTime

    def executionTime: ExecutionTime
  }

  case class PassResult(testSet: String, testCase: String, compilationTime: CompilationTime, executionTime: ExecutionTime) extends TestResult

  case class AssumptionFailedResult(testSet: String, testCase: String, compilationTime: CompilationTime, executionTime: ExecutionTime, reason: String) extends TestResult

  case class FailureResult(testSet: String, testCase: String, compilationTime: CompilationTime, executionTime: ExecutionTime, reason: String) extends TestResult

  case class ErrorResult(testSet: String, testCase: String, compilationTime: CompilationTime, executionTime: ExecutionTime, t: Throwable) extends TestResult

  private val EXPECTED_VARIABLE_NAME = "expected"
  private val RESULT_VARIABLE_NAME = "result"
  private val QUERY_NORMALIZED_SPACE =
    s"""
       | declare variable $$result external;
       |
       | normalize-space($$result)
       |""".stripMargin
  private val QUERY_ASSERT_STRING_VALUE_NORMALIZED_SPACE =
    s"""
       | declare variable $$result external;
       |
       | normalize-space(string-join(for $$r in $$result return string($$r), " "))
       |""".stripMargin
  private val QUERY_ASSERT_STRING_VALUE =
    s"""
       | declare variable $$result external;
       |
       | string-join(for $$r in $$result return string($$r), " ")
       |""".stripMargin
  private val QUERY_DEFAULT_SERIALIZATION =
    """
      |xquery version "3.1";
      |declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
      |
      |declare variable $local:default-serialization :=
      |  <output:serialization-parameters>
      |    <output:method value="xml"/>
      |    <output:indent value="no"/>
      |    <output:omit-xml-declaration value="yes"/>
      |  </output:serialization-parameters>;
      |
      |""".stripMargin
  private val QUERY_ASSERT_XML_SERIALIZATION =
    s"""
       | $QUERY_DEFAULT_SERIALIZATION
       |
       | declare variable $$result external;
       |
       | fn:serialize($$result, $$local:default-serialization)
       |""".stripMargin

  private val QUERY_SERIALIZATION_MATCHES =
    """
      | declare variable $result external;
      | declare variable $pattern external;
      | declare variable $flags external;
      |
      | fn:matches($result, $pattern, $flags)
      |""".stripMargin

  private val WILDCARD_ERROR_CODE = "*"

  private def matchesErrorCode(expected: String, actual: String): Boolean =
    expected == actual || expected == WILDCARD_ERROR_CODE

  private def expandAssertions(result: XQTSParserActor.Result): List[XQTSParserActor.Result] = {
    result match {
      case group: Assertions => group.assertions.flatMap(expandAssertions)
      case other: XQTSParserActor.Result => List(other)
    }
  }

  private[runner] def containsExpectedError(assertions: Assertions, actualError: String): Boolean = {
    assertions.assertions.flatMap(expandAssertions).exists {
      case Error(expected) => matchesErrorCode(expected, actualError)
      case AssertSerializationError(expected) => matchesErrorCode(expected, actualError)
      case _ => false
    }
  }

  private[runner] def isExpectedError(expectedResult: XQTSParserActor.Result, actualError: String): Boolean = {
    expectedResult match {
      case Error(expectedError) => matchesErrorCode(expectedError, actualError)
      case AssertSerializationError(expectedError) => matchesErrorCode(expectedError, actualError)
      case group: Assertions => containsExpectedError(group, actualError)
      case _ => false
    }
  }

  private[runner] def matchQueryError(testSetName: TestSetName, testCaseName: TestCaseName, compilationTime: CompilationTime, executionTime: ExecutionTime, maybeExpectedResult: Option[XQTSParserActor.Result], queryError: QueryError): TestResult = {
    maybeExpectedResult match {
      case Some(expectedResult) if isExpectedError(expectedResult, queryError.errorCode) =>
        PassResult(testSetName, testCaseName, compilationTime, executionTime)
      case Some(expectedResult) =>
        FailureResult(testSetName, testCaseName, compilationTime, executionTime, s"Expected: '$expectedResult', but query returned an error: $queryError")
      case None =>
        ErrorResult(testSetName, testCaseName, compilationTime, executionTime, new IllegalStateException("No defined expected result"))
    }
  }

  private[runner] case class AssertionContext(
    testSetName: TestSetName,
    testCaseName: TestCaseName,
    compilationTime: CompilationTime,
    executionTime: ExecutionTime,
    assertionNamespaces: Seq[Namespace] = Seq.empty,
    serializationProperties: Properties = new Properties()
  )

  private[runner] def evaluateAssertSerializationError(connection: ExistConnection, ctx: AssertionContext, expected: String, actual: ExistServer.QueryResult): TestResult = {
    connection.serializeSequence(actual, ctx.serializationProperties, normalize = true) match {
      case Left(existServerException) =>
        ErrorResult(ctx.testSetName, ctx.testCaseName, ctx.compilationTime + existServerException.compilationTime, ctx.executionTime + existServerException.executionTime, existServerException)

      case Right(Left(queryError)) if matchesErrorCode(expected, queryError.errorCode) =>
        PassResult(ctx.testSetName, ctx.testCaseName, ctx.compilationTime, ctx.executionTime)

      case Right(Left(queryError)) =>
        FailureResult(ctx.testSetName, ctx.testCaseName, ctx.compilationTime, ctx.executionTime, s"assert-serialization-error: expected='$expected' actual='${queryError.errorCode}'")

      case Right(Right(serialized)) =>
        FailureResult(ctx.testSetName, ctx.testCaseName, ctx.compilationTime, ctx.executionTime, s"assert-serialization-error: expected='$expected', but query returned result='$serialized'")
    }
  }

  private[runner] def evaluateSerializationMatches(connection: ExistConnection, ctx: AssertionContext, expectedRegexStr: String, flags: Option[String], actual: ExistServer.QueryResult): TestResult = {
    connection.serializeSequence(actual, ctx.serializationProperties) match {
      case Left(existServerException) =>
        ErrorResult(ctx.testSetName, ctx.testCaseName, ctx.compilationTime + existServerException.compilationTime, ctx.executionTime + existServerException.executionTime, existServerException)

      case Right(Left(queryError)) =>
        FailureResult(ctx.testSetName, ctx.testCaseName, ctx.compilationTime, ctx.executionTime, s"serialization-matches raised ${queryError.errorCode}: ${queryError.message}")

      case Right(Right(actualStr)) =>
        val externalVars = Seq(
          RESULT_VARIABLE_NAME -> new StringValue(actualStr),
          "pattern" -> new StringValue(expectedRegexStr),
          "flags" -> new StringValue(flags.getOrElse(""))
        )
        connection.executeQuery(QUERY_SERIALIZATION_MATCHES, cacheCompiled = true, None, None, Seq.empty, Seq.empty, Seq.empty, ctx.assertionNamespaces, externalVars) match {
          case Left(existServerException) =>
            ErrorResult(ctx.testSetName, ctx.testCaseName, ctx.compilationTime + existServerException.compilationTime, ctx.executionTime + existServerException.executionTime, existServerException)

          case Right(Result(Left(queryError), errCompilationTime, errExecutionTime)) =>
            FailureResult(ctx.testSetName, ctx.testCaseName, ctx.compilationTime + errCompilationTime, ctx.executionTime + errExecutionTime, s"assert-serialization raised ${queryError.errorCode}: ${queryError.message}")

          case Right(Result(Right(actualQueryResult), resCompilationTime, resExecutionTime)) =>
            val totalCompilationTime = ctx.compilationTime + resCompilationTime
            val totalExecutionTime = ctx.executionTime + resExecutionTime
            if (actualQueryResult.getItemCount == 1
              && actualQueryResult.itemAt(0).isInstanceOf[BooleanValue]
              && actualQueryResult.itemAt(0).asInstanceOf[BooleanValue].effectiveBooleanValue()) {
              PassResult(ctx.testSetName, ctx.testCaseName, totalCompilationTime, totalExecutionTime)
            } else {
              FailureResult(ctx.testSetName, ctx.testCaseName, totalCompilationTime, totalExecutionTime, s"serializationMatches: expected='$expectedRegexStr', actual='$actualStr'")
            }
        }
    }
  }

  private lazy val ignorableWrapperComparisonFormatter = new IgnorableWrapperComparisonFormatter()

  /*
   Resolved Environment resources
   */
  case class ResolvedSchema(path: Path, data: Array[Byte])

  case class ResolvedSource(path: Path, data: Array[Byte])

  case class ResolvedResource(path: Path, data: Array[Byte])

  case class ResolvedEnvironment(resolvedSchemas: Seq[ResolvedSchema] = Seq.empty, resolvedSources: Seq[ResolvedSource] = Seq.empty, resolvedResources: Seq[ResolvedResource] = Seq.empty, resolvedQuery: Option[String] = None)

  case class PendingTestCase(runTestCase: RunTestCase, resolvedEnvironment: ResolvedEnvironment)

  private def merge(existing: Map[Path, Seq[TestCaseId]])(id: TestCaseId, additions: List[() => Path]): Map[Path, Seq[TestCaseId]] = {
    additions.foldLeft(existing) { (accum, x) =>
      accum + (x() -> (accum.get(x()).getOrElse(Seq.empty) :+ id))
    }
  }

  private def merge1(existing: Map[Path, Seq[TestCaseId]])(id: TestCaseId, addition: Path): Map[Path, Seq[TestCaseId]] = {
    existing + (addition -> (existing.get(addition).getOrElse(Seq.empty) :+ id))
  }

  private def addIfNotPresent(existing: Map[TestCaseId, PendingTestCase])(runTestCase: RunTestCase): Map[TestCaseId, PendingTestCase] = {
    val testCaseId = (runTestCase.testSetRef.name, runTestCase.testCase.name)
    existing.get(testCaseId) match {
      case Some(_) => existing
      case None => existing + (testCaseId -> PendingTestCase(runTestCase, ResolvedEnvironment()))
    }
  }

  // NOTE for the add* functions below: a TestCaseId registered in an
  // awaiting* map but absent from `pending` (e.g. a stray or duplicate
  // resource notification) is skipped with a warning — throwing here would
  // crash the routee and silently drop every test case pending in it.

  private def addSchemas(pending: Map[TestCaseId, PendingTestCase])(testCases: Seq[TestCaseId], path: Path, value: Array[Byte]): Map[TestCaseId, PendingTestCase] = {
    testCases.foldLeft(pending) { (accum, x) =>
      accum.get(x) match {
        case Some(pendingTestCase) =>
          accum + (x -> pendingTestCase.copy(resolvedEnvironment = pendingTestCase.resolvedEnvironment.copy(resolvedSchemas = pendingTestCase.resolvedEnvironment.resolvedSchemas :+ ResolvedSchema(path, value))))
        case None =>
          logger.warn(s"Ignoring schema $path for unknown pending Test Case: $x")
          accum
      }
    }
  }

  private def addSources(pending: Map[TestCaseId, PendingTestCase])(testCases: Seq[TestCaseId], path: Path, value: Array[Byte]): Map[TestCaseId, PendingTestCase] = {
    testCases.foldLeft(pending) { (accum, x) =>
      accum.get(x) match {
        case Some(pendingTestCase) =>
          accum + (x -> pendingTestCase.copy(resolvedEnvironment = pendingTestCase.resolvedEnvironment.copy(resolvedSources = pendingTestCase.resolvedEnvironment.resolvedSources :+ ResolvedSource(path, value))))
        case None =>
          logger.warn(s"Ignoring source $path for unknown pending Test Case: $x")
          accum
      }
    }
  }

  private def addResources(pending: Map[TestCaseId, PendingTestCase])(testCases: Seq[TestCaseId], path: Path, value: Array[Byte]): Map[TestCaseId, PendingTestCase] = {
    testCases.foldLeft(pending) { (accum, x) =>
      accum.get(x) match {
        case Some(pendingTestCase) =>
          accum + (x -> pendingTestCase.copy(resolvedEnvironment = pendingTestCase.resolvedEnvironment.copy(resolvedResources = pendingTestCase.resolvedEnvironment.resolvedResources :+ ResolvedResource(path, value))))
        case None =>
          logger.warn(s"Ignoring resource $path for unknown pending Test Case: $x")
          accum
      }
    }
  }

  private def addQueryStrs(pending: Map[TestCaseId, PendingTestCase])(testCases: Seq[TestCaseId], path: Path, value: Array[Byte]): Map[TestCaseId, PendingTestCase] = {
    testCases.foldLeft(pending) { (accum, x) =>
      accum.get(x) match {
        case Some(pendingTestCase) =>
          accum + (x -> pendingTestCase.copy(resolvedEnvironment = pendingTestCase.resolvedEnvironment.copy(resolvedQuery = Some(new String(value, UTF_8)))))
        case None =>
          logger.warn(s"Ignoring query $path for unknown pending Test Case: $x")
          accum
      }
    }
  }

  private def notIn(existing: Map[Path, Seq[TestCaseId]])(testCase: TestCaseId): Boolean = {
    !existing.values.flatten.toSeq.contains(testCase)
  }
}

private object IgnorableWrapper {
  val IGNORABLE_WRAPPER_ELEM_NAME = "ignorable-wrapper"
  lazy val IGNORABLE_WRAPPER_XPATH_PREFIX = Pattern.compile("""^/ignorable-wrapper(?:\[[0-9]+\])?""")
}

/**
 * Exactly the same as [[DefaultComparisonFormatter# getDescription ( Comparison )]]
 * except that we drop the leading "/ignorable-wrapper" from the XPath.
 */
private class IgnorableWrapperComparisonFormatter extends DefaultComparisonFormatter {

  private def abbridgeXPath(xpath: String): String = {
    val matcher = IGNORABLE_WRAPPER_XPATH_PREFIX.matcher(xpath)
    matcher.replaceFirst("") match {
      case empty if empty.isEmpty => "/"
      case xpath => xpath
    }
  }

  override def getDescription(difference: Comparison): String = {
    val `type` = difference.getType
    val description = `type`.getDescription
    val controlDetails = difference.getControlDetails
    val testDetails = difference.getTestDetails

    val controlXPath = abbridgeXPath(controlDetails.getXPath)
    val testXPath = abbridgeXPath(testDetails.getXPath)

    val controlTarget = getShortString(controlDetails.getTarget, controlXPath, `type`)
    val testTarget = getShortString(testDetails.getTarget, testXPath, `type`)
    if (`type` eq ComparisonType.ATTR_NAME_LOOKUP) {
      String.format("Expected %s '%s' - comparing %s to %s", description, controlXPath, controlTarget, testTarget)
    } else {
      String.format("Expected %s '%s' but was '%s' - comparing %s to %s", description, getValue(controlDetails.getValue, `type`), getValue(testDetails.getValue, `type`), controlTarget, testTarget)
    }
  }
}
