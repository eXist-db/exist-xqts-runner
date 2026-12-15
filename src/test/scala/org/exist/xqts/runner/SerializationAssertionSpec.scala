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

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.Properties
import javax.xml.transform.TransformerException
import org.exist.xqts.runner.ExistServer.{QueryError, Result}
import org.exist.xqts.runner.TestCaseRunnerActor.{AssertionContext, ErrorResult, FailureResult, PassResult, TestResult}
import org.exist.xqts.runner.XQTSParserActor.{AllOf, AnyOf, AssertSerializationError, AssertTrue, Error}
import org.exist.xquery.{ErrorCodes, XPathException}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.xml.sax.SAXException

class SerializationAssertionSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll {

  private val MINIMAL_CONF_XML =
    """<exist>
      |  <db-connection cacheSize="48M" collectionCache="24M" database="native" files="data" pageSize="4096">
      |    <pool max="20" min="1" sync-period="120000" wait-before-shutdown="120000"/>
      |    <recovery enabled="no" group-commit="no" journal-dir="data" size="100M" sync-on-commit="no"/>
      |  </db-connection>
      |  <serializer add-exist-id="none" compress-output="no" enable-xinclude="yes" enable-xsl="no" indent="no" match-tagging-attributes="no" match-tagging-elements="no"/>
      |  <xquery enable-java-binding="no" raise-error-on-failed-retrieval="yes">
      |    <builtin-modules>
      |      <module uri="http://www.w3.org/2005/xpath-functions/array" class="org.exist.xquery.functions.array.ArrayModule"/>
      |      <module uri="http://www.w3.org/2005/xpath-functions/map" class="org.exist.xquery.functions.map.MapModule"/>
      |      <module uri="http://www.w3.org/2005/xpath-functions/math" class="org.exist.xquery.functions.math.MathModule"/>
      |    </builtin-modules>
      |  </xquery>
      |</exist>
      |""".stripMargin

  private var tempConfFile: Path = _
  private var server: ExistServer = _
  private var connection: ExistConnection = _

  override def beforeAll(): Unit = {
    tempConfFile = Files.createTempFile("xqts-runner-serialization-spec", ".xml")
    Files.writeString(tempConfFile, MINIMAL_CONF_XML, UTF_8)
    server = ExistServer.start(tempConfFile).fold(t => fail("Failed to start embedded eXist-db", t), identity)
    connection = server.getConnection()
  }

  override def afterAll(): Unit = {
    if (server != null) {
      server.stopServer()
    }
    if (tempConfFile != null) {
      Files.deleteIfExists(tempConfFile)
    }
  }

  private def execute(query: String): Result = {
    connection.executeQuery(query, cacheCompiled = false, None, None) match {
      case Left(err) => fail(s"Query threw server exception: ${err.getMessage}", err)
      case Right(res) => res
    }
  }

  private def executeSuccess(query: String): (ExistServer.QueryResult, Properties) = {
    val res = execute(query)
    res.result match {
      case Left(qe) => fail(s"Expected query result, got error ${qe.errorCode}: ${qe.message}")
      case Right(seq) => (seq, res.serializationProperties)
    }
  }

  private def ctx(props: Properties): AssertionContext =
    AssertionContext("serialization-spec", "test-case", 0L, 0L, serializationProperties = props)

  "ExistServer.serializationErrorFromSax" should {

    "extract err:-prefixed W3C serialization codes from SAXException messages" in {
      val err = ExistServer.serializationErrorFromSax(new SAXException("err:SERE0020 Numeric value -INF cannot be represented in JSON"))
      err.errorCode shouldBe "SERE0020"
    }

    "extract bare W3C serialization codes from SAXException messages" in {
      val err = ExistServer.serializationErrorFromSax(new SAXException("Error SENR0001: attribute 'a' has no parent element"))
      err.errorCode shouldBe "SENR0001"
    }

    "extract XPathException error codes wrapped inside a SAXException" in {
      val xp = new XPathException(ErrorCodes.SEPM0016, "invalid parameter value")
      val err = ExistServer.serializationErrorFromSax(new SAXException("serialization failed", xp))
      err.errorCode shouldBe "SEPM0016"
    }

    "walk nested cause chains for serialization error codes" in {
      val inner = new SAXException("err:SERE0023 Sequence of 2 items cannot be serialized as JSON")
      val middle = new TransformerException("transform failed", inner)
      val outer = new SAXException("outer", middle)
      ExistServer.serializationErrorFromSax(outer).errorCode shouldBe "SERE0023"
    }

    "fall back to SENR0001 for uncoded SAXExceptions" in {
      val err = ExistServer.serializationErrorFromSax(new SAXException("unexpected serialization failure"))
      err.errorCode shouldBe "SENR0001"
    }
  }

  "TestCaseRunnerActor.matchQueryError" should {

    "match AssertSerializationError when checkOptions raises a serialization parameter error" in {
      val qe = QueryError("SEPM0016", "invalid html-version")
      TestCaseRunnerActor.matchQueryError("set", "case", 1L, 2L, Some(AssertSerializationError("SEPM0016")), qe) shouldBe a[PassResult]
      TestCaseRunnerActor.matchQueryError("set", "case", 1L, 2L, Some(AssertSerializationError("*")), qe) shouldBe a[PassResult]
      TestCaseRunnerActor.matchQueryError("set", "case", 1L, 2L, Some(AssertSerializationError("SENR0001")), qe) shouldBe a[FailureResult]
    }

    "match AssertSerializationError inside AnyOf and AllOf (including nested)" in {
      val qe = QueryError("SEPM0016", "invalid html-version")
      val anyOf = AnyOf(List(Error("XQST0109"), AssertSerializationError("SEPM0016")))
      val nested = AnyOf(List(AllOf(List(AssertSerializationError("SEPM0016")))))
      TestCaseRunnerActor.matchQueryError("set", "case", 1L, 2L, Some(anyOf), qe) shouldBe a[PassResult]
      TestCaseRunnerActor.matchQueryError("set", "case", 1L, 2L, Some(nested), qe) shouldBe a[PassResult]
    }

    "match Error exact code and wildcard" in {
      val qe = QueryError("XPTY0004", "type mismatch")
      TestCaseRunnerActor.matchQueryError("set", "case", 1L, 2L, Some(Error("XPTY0004")), qe) shouldBe a[PassResult]
      TestCaseRunnerActor.matchQueryError("set", "case", 1L, 2L, Some(Error("*")), qe) shouldBe a[PassResult]
      TestCaseRunnerActor.matchQueryError("set", "case", 1L, 2L, Some(AssertTrue), qe) shouldBe a[FailureResult]
      TestCaseRunnerActor.matchQueryError("set", "case", 1L, 2L, None, qe) shouldBe a[ErrorResult]
    }
  }

  "serialization-matches" should {

    "serialize maps with declare option output:method \"json\"" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "json";
          |map { "a": 1 }""".stripMargin
      )
      TestCaseRunnerActor.evaluateSerializationMatches(connection, ctx(props), """^\{"a":\s*1\}$""", None, seq) shouldBe a[PassResult]
    }

    "serialize maps with declare option output:method \"adaptive\"" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "adaptive";
          |map { "a": 1 }""".stripMargin
      )
      TestCaseRunnerActor.evaluateSerializationMatches(connection, ctx(props), """map\{"a":1\}""", None, seq) shouldBe a[PassResult]
    }

    "serialize empty HTML elements with declare option output:method \"html\"" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "html";
          |<html/>""".stripMargin
      )
      TestCaseRunnerActor.evaluateSerializationMatches(connection, ctx(props), """<html></html>""", None, seq) shouldBe a[PassResult]
    }

    "respect declare option output:item-separator" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:omit-xml-declaration "yes";
          |declare option output:item-separator "==";
          |(1, 2, 3, 4)""".stripMargin
      )
      TestCaseRunnerActor.evaluateSerializationMatches(connection, ctx(props), """^1==2==3==4$""", None, seq) shouldBe a[PassResult]
    }

    "preserve raw newlines instead of sanitizing them to comma-space" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "text";
          |"line1&#10;line2"""".stripMargin
      )
      TestCaseRunnerActor.evaluateSerializationMatches(connection, ctx(props), "^line1\nline2$", None, seq) shouldBe a[PassResult]
    }

    "handle regexes containing string-constructor delimiters and quotes without XPST0003" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "text";
          |'a`]b``[c"d'""".stripMargin
      )
      TestCaseRunnerActor.evaluateSerializationMatches(connection, ctx(props), """^a`\]b``\[c"d$""", None, seq) shouldBe a[PassResult]
    }

    "pass regex flags to fn:matches" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "text";
          |"Hello&#10;World"""".stripMargin
      )
      TestCaseRunnerActor.evaluateSerializationMatches(connection, ctx(props), "^hello.world$", Some("is"), seq) shouldBe a[PassResult]
    }

    "return FailureResult rather than throwing when serialization raises an error" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "xml";
          |map { "a": 1 }""".stripMargin
      )
      val res: TestResult = TestCaseRunnerActor.evaluateSerializationMatches(connection, ctx(props), ".*", None, seq)
      res shouldBe a[FailureResult]
      res.asInstanceOf[FailureResult].reason should include("SENR0001")
    }
  }

  "assert-serialization-error" should {

    "raise SERE0020 for -INF under output:method \"json\"" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "json";
          |-xs:double('INF')""".stripMargin
      )
      TestCaseRunnerActor.evaluateAssertSerializationError(connection, ctx(props), "SERE0020", seq) shouldBe a[PassResult]
      TestCaseRunnerActor.evaluateAssertSerializationError(connection, ctx(props), "*", seq) shouldBe a[PassResult]
      TestCaseRunnerActor.evaluateAssertSerializationError(connection, ctx(props), "SENR0001", seq) shouldBe a[FailureResult]
    }

    "raise SERE0023 for multi-item sequences under output:method \"json\"" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "json";
          |(1, 2)""".stripMargin
      )
      TestCaseRunnerActor.evaluateAssertSerializationError(connection, ctx(props), "SERE0023", seq) shouldBe a[PassResult]
    }

    "raise SERE0021 for function items under output:method \"json\"" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "json";
          |fn:true#0""".stripMargin
      )
      TestCaseRunnerActor.evaluateAssertSerializationError(connection, ctx(props), "SERE0021", seq) shouldBe a[PassResult]
    }

    "raise SENR0001 for standalone attribute nodes under default XML serialization" in {
      val (seq, props) = executeSuccess("""attribute a { "1" }""")
      TestCaseRunnerActor.evaluateAssertSerializationError(connection, ctx(props), "SENR0001", seq) shouldBe a[PassResult]
    }

    "raise SENR0001 for maps under explicit output:method \"xml\"" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "xml";
          |map { "a": 1 }""".stripMargin
      )
      TestCaseRunnerActor.evaluateAssertSerializationError(connection, ctx(props), "SENR0001", seq) shouldBe a[PassResult]
    }

    "fail when serialization succeeds under output:method \"json\" for a map" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "json";
          |map { "a": 1 }""".stripMargin
      )
      TestCaseRunnerActor.evaluateAssertSerializationError(connection, ctx(props), "SENR0001", seq) shouldBe a[FailureResult]
    }

    "not mutate Result.serializationProperties across repeated assertions" in {
      val (seq, props) = executeSuccess(
        """declare namespace output = "http://www.w3.org/2010/xslt-xquery-serialization";
          |declare option output:method "json";
          |map { "a": 1 }""".stripMargin
      )
      val beforeKeys = props.stringPropertyNames()
      TestCaseRunnerActor.evaluateSerializationMatches(connection, ctx(props), """^\{"a":\s*1\}$""", None, seq) shouldBe a[PassResult]
      props.stringPropertyNames() shouldBe beforeKeys
    }
  }
}
