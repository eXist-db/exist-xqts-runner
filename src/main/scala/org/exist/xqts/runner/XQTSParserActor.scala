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

import java.net.URI
import java.nio.file.Path
import java.util.regex.Pattern
import org.apache.pekko.actor.Actor

import javax.xml.namespace.QName
import net.sf.saxon.value.AnyURIValue
import org.exist.xqts.runner.XQTSParserActor.DependencyType
import org.exist.xqts.runner.XQTSParserActor.Feature
import org.exist.xqts.runner.XQTSParserActor.Spec
import org.exist.xqts.runner.XQTSParserActor.XmlVersion
import org.exist.xqts.runner.XQTSParserActor.XsdVersion

import scala.annotation.unused

/**
 * An initial Actor that parses
 * an XQTS.
 *
 * @author Adam Retter <adam@evolvedbinary.com>
 */
trait XQTSParserActor extends Actor {
}

/**
 * Objects and Classes that are used for parsing an XQTS.
 *
 * @author Adam Retter <adam@evolvedbinary.com>
 */
object XQTSParserActor {
  case class Parse(xqtsVersion: XQTSVersion, xqtsPath: Path, features: Set[Feature], specs: Set[Spec], xmlVersions: Set[XmlVersion], xsdVersions: Set[XsdVersion], testSets: Either[Set[String], Pattern], testCases: Either[Set[String], Pattern], excludeTestSets: Set[String], excludeTestCases: Set[String])

  case class ParseComplete(xqtsVersion: XQTSVersion, xqtsPath: Path, matchedTestSets: Int)

  enum Validation:
    case strict, lax, skip

  object Role {
    def parse(role: String): Role = {
      role match {
        case "." => ContextItemRole
        case _ if role.charAt(0).equals('$') => ExternalVariableRole(role.substring(1))
        case _ => throw new IllegalArgumentException(s"source role: '$role' is not a valid role")
      }
    }

    def isContextItem(role: Role): Boolean = {
      role == ContextItemRole
    }
  }

  sealed abstract class Role

  case object ContextItemRole extends Role

  case class ExternalVariableRole(name: String) extends Role


  case class Sandpit(path: Path)

  case class Environment(name: String, schemas: List[Schema] = List.empty, sources: List[Source] = List.empty, resources: List[Resource] = List.empty, params: List[Param] = List.empty, contextItem: Option[String] = None, decimalFormats: List[DecimalFormat] = List.empty, namespaces: List[Namespace] = List.empty, collections: List[Collection] = List.empty, staticBaseUri: Option[String] = None, collation: Option[Collation] = None, sandpit: Option[Sandpit] = None)

  case class Schema(uri: Option[AnyURIValue], file: Option[Path], xsdVersion: Float = 1.0f, description: Option[String] = None, created: Option[Created] = None, modifications: List[Modified] = List.empty)

  case class Source(role: Option[Role], file: Path, uri: Option[String], validation: Option[Validation] = None, mutable: Boolean = false, declared: Boolean = false, description: Option[String] = None, created: Option[Created] = None, modifications: List[Modified] = List.empty)

  case class Resource(file: Path, uri: String, mediaType: Option[String] = None, encoding: Option[String], description: Option[String] = None, created: Option[Created] = None, modifications: List[Modified] = List.empty)

  case class Param(name: String, select: Option[String] = None, as: Option[String] = None, source: Option[String] = None, declared: Boolean = false)

  case class DecimalFormat(name: Option[QName] = None, decimalSeparator: Option[Int] = None, exponentSeparator: Option[Int] = None, groupingSeparator: Option[Int] = None, zeroDigit: Option[Int] = None, digit: Option[Int] = None, minusSign: Option[Int] = None, percent: Option[Int] = None, perMille: Option[Int] = None, patternSeparator: Option[Int] = None, infinity: Option[String] = None, notANumber: Option[String] = None)

  case class Namespace(prefix: String, uri: URI)

  case class Collection(uri: AnyURIValue, sources: List[Source] = List.empty)

  case class Collation(uri: URI, default: Boolean = false)

  case class Created(by: String, on: String)

  case class Modified(by: String, on: String, change: String)

  case class TestSetRef(xqtsVersion: XQTSVersion, name: String, file: Path)

  type TestSetName = String
  type TestCaseName = String
  type TestCaseId = (TestSetName, TestCaseName)

  case class TestSet(name: TestSetName, covers: String, description: Option[String] = None, links: Seq[Link] = List.empty, dependencies: Seq[Dependency] = Seq.empty, testCases: Seq[TestCase] = Seq.empty)

  case class Link(`type`: String, document: String, section: Option[String] = None)

  case class Module(uri: AnyURIValue, file: Path)

  case class Dependency(`type`: DependencyType, value: String, satisfied: Boolean)

  case class TestCase(file: Path, name: TestCaseName, covers: String, description: Option[String] = None, created: Option[Created] = None, modifications: Seq[Modified] = Seq.empty, environment: Option[Environment] = None, modules: Seq[Module] = Seq.empty, dependencies: Seq[Dependency] = Seq.empty, test: Option[Either[String, Path]] = None, updateTests: Seq[Either[String, Path]] = Seq.empty, result: Option[Result] = None)

  sealed trait Result

  /*
   XQTS Assertions
  */
  sealed trait Assertion extends Result

  sealed trait Assertions extends Result {
    def assertions: List[Result]

    def :+(assertion: Result): Assertions
  }

  case class AllOf(assertions: List[Result]) extends Assertions {
    override def :+(assertion: Result): AllOf = this.copy(assertions = this.assertions :+ assertion)
  }

  case class AnyOf(assertions: List[Result]) extends Assertions {
    override def :+(assertion: Result): AnyOf = this.copy(assertions = this.assertions :+ assertion)
  }

  case class Not(assertion: Option[Result] = None) extends Assertion

  sealed trait ValueAssertion[T] extends Assertion {
    def expected: T
  }

  case class Assert(expected: String) extends ValueAssertion[String]

  case class AssertCount(expected: Int) extends ValueAssertion[Int]

  case class AssertDeepEquals(expected: String) extends ValueAssertion[String]

  case class AssertEq(expected: String) extends ValueAssertion[String]

  case class AssertPermutation(expected: String) extends ValueAssertion[String]

  case class AssertSerializationError(expected: String) extends ValueAssertion[String]

  case class AssertStringValue(value: String, normalizeSpace: Boolean) extends Assertion

  case class AssertType(expected: String) extends ValueAssertion[String]

  case class AssertXml(expected: Either[String, Path], ignorePrefixes: Boolean = false, normalizeWhitespace: Boolean = false) extends ValueAssertion[Either[String, Path]]

  case class SerializationMatches(expected: Either[String, Path], flags: Option[String] = None) extends ValueAssertion[Either[String, Path]]

  case object AssertEmpty extends Assertion

  case object AssertTrue extends Assertion

  case object AssertFalse extends Assertion

  /** Assertion for "Inspect" comparisons that always passes (requires manual review). */
  case object AssertInspect extends Assertion

  case class Error(expected: String) extends ValueAssertion[String]

  /**
   * Enumeration of XQTS dependency types.
   */
  enum DependencyType(val xqtsName: String):
    case Calendar extends DependencyType("calendar")
    case CollectionStability extends DependencyType("collection-stability")
    case DefaultLanguage extends DependencyType("default-language")
    case DirectoryAsCollectionUri extends DependencyType("directory-as-collection-uri")
    case Feature extends DependencyType("feature")
    case FormatIntegerSequence extends DependencyType("format-integer-sequence")
    case Language extends DependencyType("language")
    case Limits extends DependencyType("limits")
    case Spec extends DependencyType("spec")
    case SchemaAware extends DependencyType("schemaAware")
    case UnicodeVersion extends DependencyType("unicode-version")
    case UnicodeNormalizationForm extends DependencyType("unicode-normalization-form")
    case XmlVersion extends DependencyType("xml-version")
    case XsdVersion extends DependencyType("xsd-version")
    case Revalidation extends DependencyType("revalidation")
    case Put extends DependencyType("put")

  object DependencyType:
    @throws[IllegalArgumentException]
    def fromXqtsName(xqtsName: String): DependencyType =
      values.find(_.xqtsName == xqtsName).getOrElse(
        throw new IllegalArgumentException(s"No dependency type with XQTS name: $xqtsName")
      )

  /**
   * Enumeration of XQTS dependency spec values.
   */
  enum Spec:
    case XP10, XP20, XP30, XP31, XP40, XQ10, XQ30, XQ31, XQ40, XT30

  object Spec:
    /**
     * Returns all specs which implement at
     * least {@code spec}.
     *
     * @param spec the least spec.
     * @return all specs that implement at least {@code spec}.
     */
    def atLeast(spec: Spec): Set[Spec] =
      spec match
        case Spec.XP10 =>
          Set(Spec.XP10, Spec.XP20, Spec.XP30, Spec.XP31, Spec.XP40)
        case Spec.XP20 =>
          Set(Spec.XP20, Spec.XP30, Spec.XP31, Spec.XP40)
        case Spec.XP30 =>
          Set(Spec.XP30, Spec.XP31, Spec.XP40)
        case Spec.XP31 =>
          Set(Spec.XP31, Spec.XP40)
        case Spec.XP40 =>
          Set(Spec.XP40)

        case Spec.XQ10 =>
          Set(Spec.XQ10, Spec.XQ30, Spec.XQ31, Spec.XQ40)
        case Spec.XQ30 =>
          Set(Spec.XQ30, Spec.XQ31, Spec.XQ40)
        case Spec.XQ31 =>
          Set(Spec.XQ31, Spec.XQ40)
        case Spec.XQ40 =>
          Set(Spec.XQ40)

        case Spec.XT30 =>
          Set(Spec.XT30)

  /**
   * Enumeration of XQTS dependency feature values.
   */
  enum Feature(val xqtsName: String):
    case CollectionStability extends Feature("collection-stability")
    case DirectoryAsCollectionUri extends Feature("directory-as-collection-uri")
    case HigherOrderFunctions extends Feature("higherOrderFunctions")
    case InfosetDTD extends Feature("infoset-dtd")
    case ModuleImport extends Feature("moduleImport")
    case NamespaceAxis extends Feature("namespace-axis")
    case SchemaLocationHint extends Feature("schema-location-hint")
    case SchemaAware extends Feature("schemaAware")
    case SchemaImport extends Feature("schemaImport")
    case SchemaValidation extends Feature("schemaValidation")
    case Serialization extends Feature("serialization")
    case StaticTyping extends Feature("staticTyping")
    case TypedData extends Feature("typedData")
    case XPath_1_0_Compatibility extends Feature("xpath-1.0-compatibility")
    case TransformXSLT extends Feature("fn-transform-XSLT")
    case TransformXSLT_30 extends Feature("fn-transform-XSLT30")
    case XQUpdate extends Feature("XQUpdate")

  object Feature:
    @throws[IllegalArgumentException]
    def fromXqtsName(xqtsName: String): Feature =
      values.find(_.xqtsName == xqtsName).getOrElse(
        throw new IllegalArgumentException(s"No feature with XQTS name: $xqtsName")
      )

  /**
   * Enumeration of XQTS dependency xsd-version values.
   */
  enum XsdVersion(val xqtsName: String):
    case XSD10 extends XsdVersion("1.0")
    case XSD11 extends XsdVersion("1.1")

  object XsdVersion:
    @throws[IllegalArgumentException]
    def fromXqtsName(xqtsName: String): XsdVersion =
      values.find(_.xqtsName == xqtsName).getOrElse(
        throw new IllegalArgumentException(s"No XSD Version with XQTS name: $xqtsName")
      )

  /**
   * Enumeration of XQTS dependency xml-version values.
   */
  enum XmlVersion(val xqtsName: String):
    case XML10_4thOrEarlier extends XmlVersion("1.0:4-")
    case XML10_5thOrLater extends XmlVersion("1.0:5+")
    case XML10 extends XmlVersion("1.0")
    case XML11 extends XmlVersion("1.1")

  object XmlVersion:
    @throws[IllegalArgumentException]
    def fromXqtsName(xqtsName: String): XmlVersion =
      values.find(_.xqtsName == xqtsName).getOrElse(
        throw new IllegalArgumentException(s"No XML Version with XQTS name: $xqtsName")
      )

    /**
     * Given a base version,
     * returns all compatible versions.
     *
     * @param base the base versions
     * @return the compatible versions
     */
    def compatible(base: XmlVersion): Set[XmlVersion] =
      base match
        case XmlVersion.XML10_4thOrEarlier =>
          Set(XmlVersion.XML10_4thOrEarlier)

        case XmlVersion.XML10_5thOrLater =>
          Set(XmlVersion.XML10_5thOrLater, XmlVersion.XML10, XmlVersion.XML11)

        case XmlVersion.XML10 =>
          Set(XmlVersion.XML10_5thOrLater, XmlVersion.XML10, XmlVersion.XML11)

        case XmlVersion.XML11 =>
          Set(XmlVersion.XML11)

  type Missing = Seq[String]

  /**
   * A test whose query imports a schema needs the Schema Import Feature, whether or not the
   * catalog declares it: the update suite's revalidation tests, for one, declare only
   * {@code XQ30+} and {@code XQUpdate}. Without {@code schemaImport} enabled such a test can only
   * fail with XQST0009, so it is skipped like any other unsatisfied dependency, unless the result
   * it expects is an error the import declaration itself raises. Only inline queries are
   * examined, and only an import in the prolog counts, not the words inside a string literal.
   *
   * @param testCase        The test-case.
   * @param enabledFeatures The features which are enabled.
   * @return the missing dependency, or an empty list
   */
  def missingSchemaImport(testCase: TestCase, enabledFeatures: Set[Feature]): Missing = {
    val queries = (testCase.test.toSeq ++ testCase.updateTests).collect { case Left(query) => query }
    // a test that accepts an error raised by the import declaration itself applies to processors
    // without schema import too: XQST0009 is that error, and the others are about its syntax or URIs
    if (!enabledFeatures.contains(Feature.SchemaImport) && queries.exists(q => IMPORT_SCHEMA.matcher(withoutCommentsAndLiterals(q)).find())
        && !testCase.result.exists(r => IMPORT_DECLARATION_ERRORS.exists(acceptsError(r, _)))) {
      Seq("feature=schemaImport (the query imports a schema)")
    } else {
      Seq.empty
    }
  }

  private def acceptsError(result: Result, code: String): Boolean = result match {
    case Error(expected) => expected == code
    case AnyOf(assertions) => assertions.exists(acceptsError(_, code))
    case AllOf(assertions) => assertions.exists(acceptsError(_, code))
    case _ => false
  }

  /**
   * The query with its comments and string literals blanked out, so that neither can look like, or
   * hide, a declaration. Comments nest; a quote inside a literal is written twice.
   */
  private[runner] def withoutCommentsAndLiterals(query: String): String = {
    val out = new StringBuilder(query.length)
    var i = 0
    var commentDepth = 0
    var quote: Option[Char] = None
    while (i < query.length) {
      val c = query.charAt(i)
      val next = if (i + 1 < query.length) query.charAt(i + 1) else '\u0000'
      quote match {
        case Some(q) =>
          if (c == q && next == q) {
            i += 1
          } else if (c == q) {
            quote = None
          }
          out.append(' ')
        case None if commentDepth > 0 =>
          if (c == '(' && next == ':') {
            commentDepth += 1
            out.append("  ")
            i += 1
          } else if (c == ':' && next == ')') {
            commentDepth -= 1
            out.append("  ")
            i += 1
          } else {
            out.append(' ')
          }
        case None =>
          if (c == '(' && next == ':') {
            commentDepth = 1
            out.append("  ")
            i += 1
          } else if (c == '"' || c == '\'') {
            quote = Some(c)
            out.append(' ')
          } else {
            out.append(c)
          }
      }
      i += 1
    }
    out.toString
  }

  /**
   * A schema import in the prolog: at the start of the query or after a preceding declaration. It is
   * matched against the query without its comments and string literals.
   */
  private val IMPORT_SCHEMA = java.util.regex.Pattern.compile("(?:^|;)\\s*import\\s+schema\\b")

  /** Errors an import schema declaration raises on a processor without the Schema Import Feature. */
  private val IMPORT_DECLARATION_ERRORS = Set("XQST0009", "XPST0003", "XQST0046", "XQST0059")

  /** The node kinds eXist-db's fn:put can store. */
  private val PUT_NODE_KINDS = Set("document", "element")

  /**
   * The XQuery Update revalidation modes eXist-db supports. Only skip: strict and lax need a
   * schema-aware processor.
   */
  private val REVALIDATION_MODES = Set("skip")


  /**
   * Checks for missing dependencies.
   *
   * @param required           The required dependencies.
   * @param enabledFeatures    The features which are enabled.
   * @param enabledSpecs       The specifications which are enabled.
   * @param enabledXmlVersions The XML versions which are enabled.
   * @param enabledXsdVersions The XSD versions which are enabled.
   * @return A list of all missing dependencies, or an empty list
   *         if there are no missing depdencies.
   */
  def missingDependencies(required: Seq[Dependency], enabledFeatures: Set[Feature], enabledSpecs: Set[Spec], enabledXmlVersions: Set[XmlVersion], enabledXsdVersions: Set[XsdVersion]): Missing = {
    type Missed = Option[String]

    def hasEnabledFeature(requiredFeature: String): Missed = {
      if (enabledFeatures.map(_.xqtsName).contains(requiredFeature)) {
        None
      } else {
        Some(requiredFeature)
      }
    }

    def hasEnabledSpec(requiredSpec: String): Missed = {
      def lookupSpecs(specStr: String): Set[Spec] = {
        if (specStr.endsWith("+")) {
          Spec.atLeast(Spec.valueOf(specStr.substring(0, specStr.length - 1)))
        } else {
          Set(Spec.valueOf(specStr))
        }
      }

      val anyRequiredSpecs: Set[Spec] = requiredSpec.split(' ').toSet.flatMap(lookupSpecs)
      if (anyRequiredSpecs.find(enabledSpecs.contains(_)).nonEmpty) {
        None
      } else {
        Some(requiredSpec)
      }
    }

    def hasEnabledXmlVersion(requiredXmlVersion: String): Missed = {
      def check(version: String): Missed = {
        val compatibleVersions: Set[XmlVersion] = XmlVersion.compatible(XmlVersion.fromXqtsName(version))
        if (compatibleVersions.find(enabledXmlVersions.contains(_)).nonEmpty) {
          None
        } else {
          Some(version)
        }
      }

      val requiredXmlVersions = requiredXmlVersion.split(' ')
      requiredXmlVersions.foldLeft(Option.empty[String]) { (accum, x) =>
        accum match {
          case missing@Some(_) => missing
          case None =>
            check(x)
        }
      }
    }

    def hasEnabledXsdVersion(requiredXsdVersion: String): Missed = {
      if (enabledXsdVersions.map(_.xqtsName).contains(requiredXsdVersion)) {
        None
      } else {
        Some(requiredXsdVersion)
      }
    }

    @unused
    def firstMissing(test: String => Missed, required: Seq[Dependency]): Missed = {
      required.foldLeft(Option.empty[String]) { case (accum, x) =>
        accum.orElse(test(x.value))
      }
    }

    /**
     * A dependency is met when the availability of what it names matches its
     * `satisfied` flag. `satisfied="false"` therefore inverts the test: the
     * test-case applies only where the dependency is *not* available.
     */
    def allMissing(test: String => Missed, required: Seq[Dependency]): Missing = {
      required.foldLeft(Seq.empty[String]) { case (accum, x) =>
        val available = test(x.value).isEmpty
        if (available == x.satisfied) {
          accum
        } else {
          val describe = s"${x.`type`.xqtsName}=${x.value}"
          (if (x.satisfied) describe else s"${describe},satisfied=false") +: accum
        }
      }
    }

    //TODO(AR) implement further dependency types
    val requiredFeatures = required.filter(_.`type` == DependencyType.Feature)
    val requiredSpecs = required.filter(_.`type` == DependencyType.Spec)
    val requiredXmlVersions = required.filter(_.`type` == DependencyType.XmlVersion)
    val requiredXsdVersions = required.filter(_.`type` == DependencyType.XsdVersion)
    val requiredPutKinds = required.filter(_.`type` == DependencyType.Put)
    val requiredRevalidationModes = required.filter(_.`type` == DependencyType.Revalidation)

    // as for spec dependencies, a value lists alternatives: any of them is enough
    def supports(supported: Set[String])(value: String): Missed = if (value.split(' ').exists(supported.contains)) None else Some(value)

    allMissing(supports(PUT_NODE_KINDS), requiredPutKinds) ++
      allMissing(supports(REVALIDATION_MODES), requiredRevalidationModes) ++
      allMissing(hasEnabledFeature, requiredFeatures) ++
      allMissing(hasEnabledSpec, requiredSpecs) ++
      allMissing(hasEnabledXmlVersion, requiredXmlVersions) ++
      allMissing(hasEnabledXsdVersion, requiredXsdVersions)
  }
}

/**
 * Exception type for errors that occure during
 * parsing of XQTS, due to unexpected structure
 * or values within the XQTS.
 *
 * @param message a description of the error.
 */
case class XQTSParseException(message: String) extends Exception(message)
