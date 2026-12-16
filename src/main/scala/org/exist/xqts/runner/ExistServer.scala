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

import java.io._
import java.nio.charset.Charset
import java.nio.file.{Files, Path, Paths}
import java.util.Properties
import java.util.regex.Pattern
import org.exist.source.{Source, StringSource}
import org.exist.storage.{DBBroker, XQueryPool}
import org.exist.storage.serializers.EXistOutputKeys
import org.exist.util.serializer.XQuerySerializer
import org.exist.xquery.{CompiledXQuery, Function, XPathException, XQuery, XQueryContext}
import org.exist.xquery.functions.fn.FunSerialize
import org.exist.xquery.value.AnyURIValue
import org.xml.sax.SAXException

import scala.annotation.tailrec
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}
import ExistServer.{CompilationTime, _}
import cats.effect.unsafe.IORuntime
import cats.effect.{Clock, IO, Resource}
import com.evolvedbinary.j8fu.function.{QuadFunctionE, TriFunctionE}

import javax.xml.namespace.QName
import javax.xml.transform.OutputKeys
import org.exist.dom.memtree.DocumentImpl
import org.exist.storage.txn.Txn
import org.exist.xmldb.XmldbURI
import org.exist.xqts.runner.XQTSParserActor.{DecimalFormat, Environment, Module, Namespace}
import org.exist.xquery.value._
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction}
import org.exist.xquery.ErrorCodes

object ExistServer {
  type ExecutionTime = Long
  type CompilationTime = Long

  case class ExistServerException(t: Throwable, compilationTime: CompilationTime = 0, executionTime: ExecutionTime = 0) extends Exception(t)

  object Result {
    def apply(queryError: QueryError, compilationTime: CompilationTime, executionTime: ExecutionTime) = new Result(Left(queryError), compilationTime, executionTime)

    def apply(queryResult: QueryResult, compilationTime: CompilationTime, executionTime: ExecutionTime) = new Result(Right(queryResult), compilationTime, executionTime)
  }

  case class Result(result: Either[QueryError, QueryResult], compilationTime: CompilationTime, executionTime: ExecutionTime) {
    /** Serialization properties extracted from the query context (e.g. declare option output:method "json") */
    var serializationProperties: Properties = new Properties()
  }

  type QueryResult = Sequence

  object QueryError {
    private val STANDARD_ERROR_NAMESPACES = Set(
      "http://www.w3.org/2005/xqt-errors",
      "http://www.exist-db.org/xqt-errors/"
    )

    def apply(xpathException: XPathException) = {
      val qname = xpathException.getErrorCode.getErrorQName
      val ns = qname.getNamespaceURI
      val code = if (ns != null && ns.nonEmpty && !STANDARD_ERROR_NAMESPACES.contains(ns)) {
        s"Q{$ns}${qname.getLocalPart}"
      } else {
        qname.getLocalPart
      }
      new QueryError(code, xpathException.getMessage)
    }
  }

  case class QueryError(errorCode: String, message: String)

  private val SERIALIZATION_ERROR_CODE_PATTERN: Pattern =
    Pattern.compile("(?:err:)?(SE(?:NR|RE|PM)\\d{4})")

  /**
   * Extracts a [[QueryError]] from a [[SAXException]] raised during serialization.
   * Walks the exception chain for an [[XPathException]] or a W3C serialization error
   * code (SENR*, SERE*, SEPM*), falling back to SENR0001 to match eXist's `fn:serialize`.
   */
  private[runner] def serializationErrorFromSax(e: SAXException): QueryError = {
    @tailrec
    def findCause(maybeThrowable: Option[Throwable]): Option[QueryError] = {
      maybeThrowable match {
        case None =>
          None
        case Some(xp: XPathException) =>
          Some(QueryError(xp))
        case Some(other: Throwable) =>
          val msg = Option(other.getMessage).getOrElse("")
          val matcher = SERIALIZATION_ERROR_CODE_PATTERN.matcher(msg)
          if (matcher.find()) {
            Some(QueryError(matcher.group(1), msg))
          } else {
            val next = other match {
              case sax: SAXException => Option(sax.getException).orElse(Option(sax.getCause))
              case _ => Option(other.getCause)
            }
            findCause(next.filterNot(_ eq other))
          }
      }
    }

    findCause(Option(e)).getOrElse(QueryError("SENR0001", Option(e.getMessage).getOrElse(e.toString)))
  }

  /**
   * The system property naming the home directory of an eXist-db installation.
   */
  val EXIST_HOME_PROPERTY = "exist.home"

  /**
   * Determines the configuration file (conf.xml) to start eXist-db with.
   *
   * The settings of the eXist-db under test, e.g. whether `fn:doc` raises
   * an error for a missing document, determine the test results, so eXist-db
   * must run with the configuration of the eXist-db version under test. The
   * runner therefore does not ship a configuration of its own.
   *
   * @param configFile the configuration file given on the command line, if any.
   * @return the configuration file, or why there is none. Without an explicit
   *         configuration file, `conf.xml` or `etc/conf.xml` in the directory
   *         named by the `exist.home` system property is used.
   */
  def configFile(configFile: Option[Path]): Either[String, Path] = configFile match {
    case Some(file) =>
      if (Files.isRegularFile(file)) {
        Right(file)
      } else {
        Left(s"The eXist-db configuration file does not exist or is not a regular file: ${file.toAbsolutePath}")
      }

    case None =>
      sys.props.get(EXIST_HOME_PROPERTY).map(Paths.get(_)) match {
        case Some(home) =>
          Seq(home.resolve("conf.xml"), home.resolve("etc").resolve("conf.xml"))
            .find(Files.isRegularFile(_))
            .toRight(s"Neither conf.xml nor etc/conf.xml exists in the directory named by the $EXIST_HOME_PROPERTY system property: ${home.toAbsolutePath}")

        case None =>
          Left(s"No eXist-db configuration given. Pass the conf.xml of the eXist-db under test with --exist-config, or set the $EXIST_HOME_PROPERTY system property to its home directory.")
      }
  }

  /**
   * Starts up an eXist-db server.
   *
   * @param configFile the eXist-db configuration file (conf.xml) to start the server with.
   *
   * @return A reference to the server, or an exception.
   */
  def start(configFile: Path): Either[Throwable, ExistServer] = {
    val server = new ExistServer(configFile)
    server.startServer() match {
      case Success(_) =>
        Right(server)
      case Failure(e) =>
        Left(e)
    }
  }

  def getVersion(): String = org.exist.Version.getVersion()

  def getCommitAbbrev(): String = {
    val commit = Option(org.exist.Version.getGitCommit()).filter(_.nonEmpty)
    commit.map(_.substring(0, 7)).getOrElse("UNKNOWN")
  }
}

/**
 * Encapsulation of operations for an exist-db server.
 *
 * @param configFile the eXist-db configuration file (conf.xml) to start the server with.
 */
class ExistServer(configFile: Path) {
  private val database = new EmbeddedDatabase(configFile)
  private val logger = Logger(classOf[ExistServer])

  /**
    * Global context attributes to set on every XQuery execution context.
    * Used by the XQFTTS catalog parser to provide stop word and thesaurus URI mappings.
    */
  @volatile var globalContextAttributes: Map[String, AnyRef] = Map.empty

  /**
   * Starts the eXist-db server.
   *
   * @return Success or Failure.
   */
  private def startServer(): Try[Unit] = Try(database.start())

  /**
   * Get a connection to the eXist-db server.
   */
  def getConnection(): ExistConnection = {
    val brokerRes = Resource.make {
      // build
      IO.delay(database.getBrokerPool.authenticate("admin", ""))
      //        .flatTap(_ => IOUtil.printlnExecutionContext("Broker/Acquire"))  // enable for debugging
    } {
      // release
      broker =>
        IO.delay(broker.close()).handleErrorWith { t =>
          logger.warn(s"Error releasing DBBroker: ${t.getMessage}", t)
          IO.unit
        }
      //          .flatTap(_ => IOUtil.printlnExecutionContext("Broker/Release"))  // enable for debugging
    }

    ExistConnection(brokerRes, () => globalContextAttributes)
  }

  /**
   * Shutdown the eXist-db server.
   *
   * A timeout thread ensures the process exits even if BrokerPool.stopAll()
   * hangs (a known issue with thread pools that accumulate during long runs).
   */
  def stopServer(): Unit = {
    val shutdownTimeout = new Thread(() => {
      Thread.sleep(30000)
      logger.warn("BrokerPool shutdown did not complete within 30 seconds, forcing exit")
      Runtime.getRuntime.halt(0)
    }, "exist-shutdown-timeout")
    shutdownTimeout.setDaemon(true)
    shutdownTimeout.start()
    database.stop()
  }
}

private[runner] object ExistConnection {
  def apply(brokerRes: Resource[IO, DBBroker], contextAttributesSupplier: () => Map[String, AnyRef] = () => Map.empty) =
    new ExistConnection(brokerRes, contextAttributesSupplier)

  @throws[XPathException]
  private[runner] def decodeTextResource(uri: String, data: Array[Byte], charset: Charset): Reader = {
    val decoder = charset.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    val decoded = try {
      decoder.decode(ByteBuffer.wrap(data)).toString
    } catch {
      case e: CharacterCodingException =>
        throw new XPathException(ErrorCodes.FOUT1190, s"Cannot decode text resource '$uri' using charset ${charset.name()}: ${e.getMessage}", e)
    }
    val withoutBom = if (decoded.nonEmpty && decoded.charAt(0) == '\uFEFF') decoded.substring(1) else decoded
    validateXmlCharacters(uri, withoutBom)
    new StringReader(withoutBom)
  }

  @throws[XPathException]
  private def validateXmlCharacters(uri: String, text: String): Unit = {
    var i = 0
    while (i < text.length) {
      val c = text.charAt(i)
      val valid =
        c == 0x9 || c == 0xA || c == 0xD ||
          (c >= 0x20 && c <= 0xD7FF) ||
          (c >= 0xE000 && c <= 0xFFFD)
      if (valid) {
        i += 1
      } else if (Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text.charAt(i + 1))) {
        i += 2
      } else {
        throw new XPathException(
          ErrorCodes.FOUT1190,
          f"Text resource '$uri' contains character not permitted in XML: U+${c.toInt}%04X"
        )
      }
    }
  }

  @throws[XPathException]
  private[runner] def unwrapParsedDocument(uri: String, parsed: Either[ExistServerException, DocumentImpl]): DocumentImpl = {
    parsed match {
      case Right(doc) => doc
      case Left(err) =>
        throw new XPathException(ErrorCodes.FODC0002, s"Cannot parse document '$uri': ${err.getMessage}", err.t)
    }
  }

  private[runner] def defaultCollationUri(environment: Option[Environment]): Option[String] =
    environment.flatMap(_.collation).filter(_.default).map(_.uri.toString)
}

/**
 * Represents a connection
 * to an eXist-db server, i.e. a [[DBBroker]]
 *
 * @param brokerRes the eXist-db broker to wrap.
 * @param contextAttributesSupplier supplies context attributes to set on each XQuery execution context.
 */
class ExistConnection(brokerRes: Resource[IO, DBBroker], contextAttributesSupplier: () => Map[String, AnyRef] = () => Map.empty) {

  /**
   * Stores a document in the database, creating its collection if need be.
   *
   * @param collectionPath the collection to store the document in.
   * @param name           the name to store the document under.
   * @param document       the document to store.
   * @return nothing, or an exception.
   */
  def storeDocument(collectionPath: String, name: String, document: DocumentImpl): Either[ExistServerException, Unit] = {
    // Stored from its serialization: the Node overload of storeDocument recurses without end in
    // MutableCollection.storeDocument(Txn, DBBroker, XmldbURI, Node, MimeType) as of eXist-db 7.0.0-beta5.
    val properties = new Properties()
    properties.setProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
    properties.setProperty(OutputKeys.INDENT, "no")
    val xml = sequenceToStringRaw(document, properties)
    inTransaction { (broker, transaction) =>
      val collection = broker.getOrCreateCollection(transaction, XmldbURI.create(collectionPath))
      try {
        broker.saveCollection(transaction, collection)
        broker.storeDocument(transaction, XmldbURI.create(name), new org.exist.util.StringInputSource(xml), org.exist.util.MimeType.XML_TYPE, collection)
      } finally {
        collection.close()
      }
    }
  }

  /**
   * Removes a collection from the database, if it exists.
   *
   * @param collectionPath the collection to remove.
   * @return nothing, or an exception.
   */
  def removeCollection(collectionPath: String): Either[ExistServerException, Unit] = {
    inTransaction { (broker, transaction) =>
      val collection = broker.openCollection(XmldbURI.create(collectionPath), org.exist.storage.lock.Lock.LockMode.WRITE_LOCK)
      if (collection != null) {
        try {
          broker.removeCollection(transaction, collection)
        } finally {
          collection.close()
        }
      }
    }
  }

  private def inTransaction(work: (DBBroker, Txn) => Unit): Either[ExistServerException, Unit] = {
    val res: IO[Unit] = brokerRes.use { broker =>
      IO.delay {
        val transaction = broker.getBrokerPool.getTransactionManager.beginTransaction()
        try {
          work(broker, transaction)
          transaction.commit()
        } finally {
          transaction.close()
        }
      }
    }
    implicit val runtime = IORuntime.global
    Try(res.unsafeRunSync()).toEither.left.map(t => ExistServerException(t))
  }

  /**
   * Execute an XQuery with eXist-db.
   *
   * @param query                  The XQuery to execute.
   * @param cacheCompiled          true if you want to cache the compiled query form.
   * @param staticBaseUri          An optional static-baseURI for the XQuery.
   * @param contextSequence        An optional context sequence for the XQuery to operate on.
   * @param availableDocuments     Any dynamically available Documents that should be available to the XQuery.
   * @param availableCollections   Any dynamically available Collections that should be available to the XQuery.
   * @param availableTextResources Any dynamically available Text Resources that should be available to the XQuery.
   * @param namespaces             Any static namespaces that should be available to the XQuery.
   * @param externalVariables      Any external variables that should be bound for the XQuery.
   * @param decimalFormats         Any changes to the `unnamed` decimal format.
   * @param modules                Any modules that should be imported for the XQuery.
   * @param xpath1Compatibility    whether XPath 1.0 backwards compatibility should be enabled.
   * @return the result or executing the query, or an exception.
   */
  def executeQuery(
                    query: String,
                    cacheCompiled: Boolean,
                    staticBaseUri: Option[String],
                    contextSequence: Option[Sequence],
                    availableDocuments: Seq[(String, Array[Byte])] = Seq.empty,
                    availableCollections: Seq[(String, List[DocumentImpl])] = Seq.empty,
                    availableTextResources: Seq[(String, Charset, Array[Byte])] = Seq.empty,
                    namespaces: Seq[Namespace] = Seq.empty,
                    externalVariables: Seq[(String, Sequence)] = Seq.empty,
                    decimalFormats: Seq[DecimalFormat] = Seq.empty,
                    modules: Seq[Module] = Seq.empty,
                    xpath1Compatibility: Boolean = false,
                    defaultCollation: Option[String] = None
                  ): Either[ExistServerException, Result] = {

    /**
     * Gets the XQuery Pool.
     *
     * @param broker the database broker.
     * @return the XQuery Pool.
     */
    def getXQueryPool(broker: DBBroker): IO[XQueryPool] = {
      IO.pure(broker.getBrokerPool.getXQueryPool)
    }

    /**
     * Gets the XQuery Service.
     *
     * @param broker the database broker.
     * @return the XQuery Service.
     */
    def getXQueryService(broker: DBBroker): IO[XQuery] = {
      IO.pure(broker.getBrokerPool.getXQueryService)
    }

    /**
     * Data class for a Compiled XQuery.
     *
     * @param compiledXquery  the compiled query itself.
     * @param xqueryContext   the context prepared for use when executing the compiled query.
     * @param compilationTime the time it took to compile the XQuery.
     */
    case class CompiledQuery(compiledXquery: CompiledXQuery, xqueryContext: XQueryContext, compilationTime: CompilationTime)

    /**
     * Gets a compiled XQuery from an the XQuery Pool.
     *
     * @param broker             the database broker.
     * @param xqueryPool         the XQuery Pool.
     * @param source             the source of the XQuery.
     * @param fnConfigureContext a function that can configure the context of the query.
     * @return The compiled XQuery from the pool, or None if the pool did not have a compiled query available.
     */
    def compiledXQueryFromPool(broker: DBBroker, xqueryPool: XQueryPool, source: Source, fnConfigureContext: XQueryContext => XQueryContext): Resource[IO, Option[CompiledQuery]] = {
      Resource.make {
        // build
        for {
          startCompilationTime <- Clock[IO].realTime.map(_.toMillis)
          maybeCompiledXQuery <- IO.delay(Option(xqueryPool.borrowCompiledXQuery(broker, source)))
          //            .flatTap(_ => IOUtil.printlnExecutionContext("CompiledQuery/Borrow"))  // enable for debugging
          maybeCompiledXQueryContext <- IO.delay(maybeCompiledXQuery.map(compiledXQuery => fnConfigureContext(compiledXQuery.getContext)))
          endCompilationTime <- Clock[IO].realTime.map(_.toMillis)
        } yield maybeCompiledXQuery.zip(maybeCompiledXQueryContext).map { case (compiledXQuery, compiledXQueryContext) => CompiledQuery(compiledXQuery, compiledXQueryContext, endCompilationTime - startCompilationTime) }
      } {
        // release
        _ match {
          case Some(compiledQuery) =>
            for {
              _ <- IO.delay(compiledQuery.xqueryContext.runCleanupTasks())
              _ <- IO.delay(xqueryPool.returnCompiledXQuery(source, compiledQuery.compiledXquery))
              //                .flatTap(_ => IOUtil.printlnExecutionContext("CompiledQuery/Return"))  // enable for debugging
            } yield IO.unit
          case None =>
            IO.unit
        }
      }
    }

    /**
     * Compiles an XQuery.
     *
     * @param broker             the database broker.
     * @param source             the source of the XQuery.
     * @param fnConfigureContext a function that can configure the context of the query.
     * @param maybeXQueryPool    if present, the query will be returned to the pool after it is used.
     * @return The compiled XQuery.
     */
    def compileXQuery(broker: DBBroker, source: Source, fnConfigureContext: XQueryContext => XQueryContext, maybeXQueryPool: Option[XQueryPool]): Resource[IO, CompiledQuery] = {
      val xqueryContextRes = Resource.make {
        // build
        IO.delay(fnConfigureContext(new XQueryContext(broker.getBrokerPool())))
        //          .flatTap(_ => IOUtil.printlnExecutionContext("CompileQuery/Build"))  // enable for debugging
      } {
        // release
        xqueryContext =>
          IO.delay(xqueryContext.runCleanupTasks())
        //            .flatTap(_ => IOUtil.printlnExecutionContext("CompileQuery/Release"))  // enable for debugging
      }

      xqueryContextRes.flatMap { xqueryContext =>
        Resource.make {
          // build
          for {
            startCompilationTime <- Clock[IO].realTime.map(_.toMillis)
            xqueryService <- getXQueryService(broker)
            compiledXQuery <- IO.delay(xqueryService.compile(xqueryContext, source))
            endCompilationTime <- Clock[IO].realTime.map(_.toMillis)
          }
          yield CompiledQuery(compiledXQuery, xqueryContext, endCompilationTime - startCompilationTime)
        } {
          // release
          compiledQuery =>
            maybeXQueryPool match {
              case Some(xqueryPool) =>
                IO.delay(xqueryPool.returnCompiledXQuery(source, compiledQuery.compiledXquery))
              case None =>
                IO.unit
            }
        }
      }
    }

    /**
     * Gets a compiled XQuery from an XQuery source.
     *
     * Handles caching of compiled XQuery:
     *
     *   1. If the cache should be used, then it will try
     *      and retrieve a compiled version. If there is no
     *      compiled version, the query source will be
     *      compiled and added to the cache, before being
     *      returned.
     *
     * 2. If the cache should not be used, then the
     * query source will be compiled before being
     * returned.
     *
     * @param broker             the database broker.
     * @param source             the source of the XQuery.
     * @param fnConfigureContext a function that can configure the context of the query.
     * @param maybeXQueryPool    if present, the query will be returned to the pool after it is used.
     * @return The compiled XQuery.
     */
    def compiledXQuery(broker: DBBroker, source: Source, fnConfigureContext: XQueryContext => XQueryContext, maybeXqueryPool: Option[XQueryPool]): Resource[IO, CompiledQuery] = {
      maybeXqueryPool match {
        case Some(xqueryPool) =>
          compiledXQueryFromPool(broker, xqueryPool, source, fnConfigureContext).flatMap { maybeCompiledQueryFromPool =>
            maybeCompiledQueryFromPool match {
              case Some(compiledQueryFromPool) => Resource.pure(compiledQueryFromPool) // use the existing query from the pool
              case None => compileXQuery(broker, source, fnConfigureContext, maybeXqueryPool) // no existing query in the pool, fallback to compiling a new query
            }
          }
        case None => compileXQuery(broker, source, fnConfigureContext, maybeXqueryPool) // compile a new query
      }
    }

    /**
     * Executes a compiled XQuery.
     *
     * @param broker          the database broker.
     * @param xqueryService   the XQuery Service.
     * @param compiledQuery   the compiled XQuery to execute.
     * @param contextSequence an optional context sequence for the XQuery to execute over.
     * @return the result of the query, or an exception.
     */
    def executeCompiledQuery(
                              broker: DBBroker,
                              xqueryService: XQuery,
                              compiledQuery: CompiledQuery,
                              contextSequence: Option[Sequence]
                            ): IO[Either[ExistServerException, Result]] = {
      def execute(
                   broker: DBBroker,
                   compiledQuery: CompiledQuery,
                   executionStartTime: ExecutionTime,
                   contextSequence: Option[Sequence]
                 ): IO[Either[ExistServerException, Result]] = {
        IO.delay {
          try {
            val resultSequence = xqueryService.execute(broker, compiledQuery.compiledXquery, contextSequence.orNull)
            // Extract serialization properties from the query context (e.g. declare option output:method "json")
            val serializationProps = new Properties()
            compiledQuery.xqueryContext.checkOptions(serializationProps)
            val result = Result(resultSequence, compiledQuery.compilationTime, System.currentTimeMillis() - executionStartTime)
            result.serializationProperties = serializationProps
            Right(result)
          } catch {
            // NOTE(AR): bugs in eXist-db's XQuery implementation can produce a StackOverflowError - handle as any other server exception
            case e: StackOverflowError =>
              Left(ExistServerException(e, compiledQuery.compilationTime, System.currentTimeMillis() - executionStartTime))
          }
        }
        //          .flatTap(_ => IOUtil.printlnExecutionContext("ExecuteQuery"))  // enable for debugging
      }

      for {
        executionStartTime <- Clock[IO].realTime.map(_.toMillis)
        errorOrResult <- execute(broker, compiledQuery, executionStartTime, contextSequence)
          .handleError(fromExecutionException(_, compiledQuery.compilationTime, System.currentTimeMillis() - executionStartTime))
      } yield errorOrResult
    }

    /**
     * Handle an XPathException differently from any other type of throwable.
     *
     * XPathException will be converted to a [[Result]] of [[QueryError]],
     * whilst any other exception will be converted to an [[ExistServerException]].
     *
     * @param t               the exception.
     * @param compilationTime the time taken to compile the XQuery.
     * @param executionTime   the time taken to execute the XQuery.
     * @return either a [[Result]], or a [[ExistServerException]].
     */
    def fromExecutionException(t: Throwable, compilationTime: CompilationTime, executionTime: ExecutionTime): Either[ExistServerException, Result] = {
      if (t.isInstanceOf[XPathException]) {
        Right(Result(QueryError(t.asInstanceOf[XPathException]), compilationTime, executionTime))
      } else if (t.isInstanceOf[ExistServerException]) {
        Left(t.asInstanceOf[ExistServerException]) // pass-through
      } else {
        Left(ExistServerException(t, compilationTime, executionTime))
      }
    }

    /**
     * Sets up the XQuery Context.
     *
     * @param context The XQuery Context to configure
     */
    def setupContext(context: XQueryContext)(
      staticBaseUri: Option[String],
      availableDocuments: Seq[(String, Array[Byte])],
      availableCollections: Seq[(String, List[DocumentImpl])],
      availableTextResources: Seq[(String, Charset, Array[Byte])],
      namespaces: Seq[Namespace],
      externalVariables: Seq[(String, Sequence)],
      decimalFormats: Seq[DecimalFormat],
      modules: Seq[Module],
      xpath1Compatibility: Boolean,
      defaultCollation: Option[String]
    ): XQueryContext = {

      // Turn on/off XPath 1.0 backwards compatibility.
      context.setBackwardsCompatibility(xpath1Compatibility)

      // set dynamically available documents (parsed lazily so malformed XML fixtures raise FODC0002 on fn:doc,
      // and memoized per query execution to preserve fn:doc node identity stability)
      type DocumentSupplier = TriFunctionE[DBBroker, Txn, String, com.evolvedbinary.j8fu.Either[DocumentImpl, org.exist.dom.persistent.DocumentImpl], XPathException]
      for ((uri, rawXml) <- availableDocuments) {
        lazy val parsed: Either[ExistServerException, DocumentImpl] = SAXParser.parseXml(rawXml)
        val supplier: DocumentSupplier = (_, _, docUri) =>
          com.evolvedbinary.j8fu.Either.Left(ExistConnection.unwrapParsedDocument(docUri, parsed))
        context.addDynamicallyAvailableDocument(uri, supplier)
      }

      // set dynamically available collections
      type CollectionSupplier = TriFunctionE[DBBroker, Txn, String, Sequence, XPathException]
      for ((uri, docs) <- availableCollections) {
        val sequence = new ValueSequence()
        docs.map(sequence.add)
        val supplier: CollectionSupplier = (_, _, _) => sequence
        context.addDynamicallyAvailableCollection(uri, supplier)
      }

      // set dynamically available text resources (decoded lazily with strict error reporting)
      type TextResourceSupplier = QuadFunctionE[DBBroker, Txn, String, Charset, Reader, XPathException]
      for ((uri, charset, data) <- availableTextResources) {
        val supplier: TextResourceSupplier = (_, _, resourceUri, requestedCharset) =>
          ExistConnection.decodeTextResource(resourceUri, data, Option(requestedCharset).getOrElse(charset))
        context.addDynamicallyAvailableTextResource(uri, charset, supplier)
      }

      // set the static base uri
      staticBaseUri.foreach(baseUri => context.setBaseURI(new AnyURIValue(baseUri)))

      // set the default collation (after static base URI so relative URIs resolve against it)
      defaultCollation.foreach(context.setDefaultCollation)

      // setup any static namespace
      for (namespace <- namespaces) {
        context.declareInScopeNamespace(namespace.prefix, namespace.uri.toString)
      }

      // bind external variables
      for ((name, value) <- externalVariables) {
        context.declareVariable(name, value)
      }

      // modify/create the decimal formats
      for (df <- decimalFormats) {
        val unnamedDecimalFormat = context.getStaticDecimalFormat(null)
        val modifiedDecimalFormat = new org.exist.xquery.DecimalFormat(
          df.decimalSeparator.getOrElse(unnamedDecimalFormat.decimalSeparator),
          df.exponentSeparator.getOrElse(unnamedDecimalFormat.exponentSeparator),
          df.groupingSeparator.getOrElse(unnamedDecimalFormat.groupingSeparator),
          df.percent.getOrElse(unnamedDecimalFormat.percent),
          df.perMille.getOrElse(unnamedDecimalFormat.perMille),
          df.zeroDigit.getOrElse(unnamedDecimalFormat.zeroDigit),
          df.digit.getOrElse(unnamedDecimalFormat.digit),
          df.patternSeparator.getOrElse(unnamedDecimalFormat.patternSeparator),
          df.infinity.getOrElse(unnamedDecimalFormat.infinity),
          df.notANumber.getOrElse(unnamedDecimalFormat.NaN),
          df.minusSign.getOrElse(unnamedDecimalFormat.minusSign)
        )

        val decimalFormatName = df.name.getOrElse(new QName(Function.BUILTIN_FUNCTION_NS, "__UNNAMED__"))
        context.setStaticDecimalFormat(org.exist.dom.QName.fromJavaQName(decimalFormatName), modifiedDecimalFormat)
      }

      for (module <- modules) {
        val fileUri: XmldbURI = XmldbURI.createInternal(module.file.toAbsolutePath.toUri.toString)
        val locations: Array[AnyURIValue] = Array(new AnyURIValue(fileUri))
        context.importModule(module.uri.getStringValue, null, locations)
      }

      context
    }

    val source = new StringSource(query)
    val fnConfigureContext: XQueryContext => XQueryContext = { ctx =>
      val configured = setupContext(ctx)(staticBaseUri, availableDocuments, availableCollections, availableTextResources, namespaces, externalVariables, decimalFormats, modules, xpath1Compatibility, defaultCollation)
      // Set global context attributes (e.g., ft.stopWordURIMap, ft.thesaurusURIMap from XQFTTS catalog)
      for ((key, value) <- contextAttributesSupplier()) {
        configured.setAttribute(key, value.asInstanceOf[Object])
      }
      configured
    }

    val res: IO[Either[ExistServerException, Result]] =
      SingleThreadedExecutorPool.newResource().use { singleThreadedExecutor =>
        val compiledQueryRes =
          for {
            broker <- brokerRes
            maybeXqueryPool <- Resource.eval(IO.pure(cacheCompiled).ifM(getXQueryPool(broker).map(Some(_)), IO.none))
            compiledQuery <- compiledXQuery(broker, source, fnConfigureContext, maybeXqueryPool)
          } yield (broker, compiledQuery)

        compiledQueryRes.evalOn(singleThreadedExecutor.executionContext).use {
          case (broker, compiledQuery) =>
            getXQueryService(broker).flatMap { xqueryService =>
              executeCompiledQuery(broker, xqueryService, compiledQuery, contextSequence)
            }.evalOn(singleThreadedExecutor.executionContext)
        }.handleError(throwable =>
          fromExecutionException(throwable, 0L, 0L)
        ) // NOTE(AR): We use 0L, 0L because an error here was ACTUALLY caused by compilation (execution errors are handled inside executeCompiledQuery), so there was no complete compilation, and also no execution
      }

    // TODO(AR) should we just return IO from here and allow the caller to do the execution?
    implicit val runtime = IORuntime.global
    val queryResult = res.unsafeRunSync()
    queryResult
  }

  // TODO(AR) should return Either[Throwable, String] type

  /**
   * Serializes a Sequence to a String
   * using Adaptive serialization.
   *
   * @param sequence the sequence to serialize.
   * @return the result of serializing the sequence.
   */
  def sequenceToStringAdaptive(sequence: Sequence): String = {
    val outputProperties = new Properties()
    outputProperties.setProperty(OutputKeys.METHOD, "adaptive") // improves the output for expected value messages
    outputProperties.setProperty(OutputKeys.INDENT, "no")
    sequenceToString(sequence, outputProperties)
  }

  // TODO(AR) should return Either[Throwable, String] type

  /**
   * Serializes a Sequence to a String
   * using XML serialization.
   *
   * @param sequence the sequence to serialize.
   * @return the result of serializing the sequence.
   */
  def sequenceToString(sequence: Sequence): String = {
    sequenceToString(sequence, new Properties())
  }

  // TODO(AR) should return Either[Throwable, String] type

  /**
   * Serializes a Sequence to a String.
   *
   * If the serialization method is not
   * set in the properties, the the XML
   * method will be used.
   *
   * @param sequence         the sequence to serialize.
   * @param outputProperties the serialization settings.
   * @return the result of serializing the sequence.
   */
  def sequenceToString(sequence: Sequence, outputProperties: Properties): String = {
    sequenceToStringImpl(sequence, outputProperties, sanitize = true)
  }

  /**
   * Serializes a Sequence to a raw String
   * without any post-processing (no newline replacement).
   * Used for serialization-matches assertions where
   * the exact serialized output must be preserved.
   */
  def sequenceToStringRaw(sequence: Sequence, outputProperties: Properties): String = {
    sequenceToStringImpl(sequence, outputProperties, sanitize = false)
  }

  /**
   * Serializes a Sequence to a raw String using the given output properties,
   * capturing serialization errors (XPathException / SAXException) as [[QueryError]]
   * rather than throwing.
   *
   * @param sequence         the sequence to serialize.
   * @param outputProperties the serialization properties (copied before use so caller's properties are not mutated).
   * @param normalize        if true, applies XDM sequence normalization via [[FunSerialize.normalize]]
   *                         when the output method requires it (XML/HTML/XHTML/text), matching `fn:serialize`
   *                         error checking (e.g. SENR0001 on standalone attribute/namespace nodes).
   * @return Left(serverException) on unexpected errors, Right(Left(queryError)) on serialization errors,
   *         or Right(Right(serialized)) on success.
   */
  def serializeSequence(
    sequence: Sequence,
    outputProperties: Properties,
    normalize: Boolean = false
  ): Either[ExistServerException, Either[QueryError, String]] = {
    try {
      Right(Right(sequenceToStringImpl(sequence, outputProperties, sanitize = false, normalize = normalize)))
    } catch {
      case e: XPathException =>
        Right(Left(QueryError(e)))
      case e: SAXException =>
        Right(Left(ExistServer.serializationErrorFromSax(e)))
      case e: StackOverflowError =>
        Left(ExistServerException(e))
      case NonFatal(e) =>
        e.getCause match {
          case xp: XPathException =>
            Right(Left(QueryError(xp)))
          case sax: SAXException =>
            Right(Left(ExistServer.serializationErrorFromSax(sax)))
          case _ =>
            Left(ExistServerException(e))
        }
    }
  }

  private def sequenceToStringImpl(sequence: Sequence, outputProperties: Properties, sanitize: Boolean, normalize: Boolean = false): String = {

    val res: IO[String] = SingleThreadedExecutorPool.newResource().use { singleThreadedExecutor =>
      val writerRes =
        for {
          broker <- brokerRes
          writer <- Resource.make(IO.delay {
            new StringWriter()
          })(writer => IO.delay {
            writer.close()
          })
        } yield (broker, writer)

      writerRes.evalOn(singleThreadedExecutor.executionContext).use {
        case (broker, writer) =>
          IO.delay {
            val propsCopy = new Properties()
            propsCopy.putAll(outputProperties)
            val serializer = new XQuerySerializer(broker, propsCopy, writer)
            val toSerialize =
              if (normalize && serializer.normalize()) {
                val itemSeparator = propsCopy.getProperty(EXistOutputKeys.ITEM_SEPARATOR, " ")
                val ctx = new XQueryContext(broker.getBrokerPool)
                FunSerialize.normalize(null, ctx, sequence, itemSeparator)
              } else {
                sequence
              }
            serializer.serialize(toSerialize)
            val result = writer.getBuffer.toString
            if (sanitize) result.replace("\r", "").replace("\n", ", ") else result
          }.evalOn(singleThreadedExecutor.executionContext)
      }
    }

    // TODO(AR) should we just return IO from here and allow the caller to do the execution?
    implicit val runtime = IORuntime.global
    res.unsafeRunSync()
  }
}
