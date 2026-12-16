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
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.exist.xqts.runner

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}

import org.apache.pekko.actor.{Actor, ActorSystem, Props}
import org.exist.xqts.runner.AssertTypeParser.TypeNode.WildcardExistTypeDescription
import org.exist.xqts.runner.TestCaseRunnerActor.RunTestCase
import org.exist.xqts.runner.XQTSParserActor._
import org.exist.xqts.runner.XQTSRunnerActor.ParsedTestSet
import org.exist.xqts.runner.qt3.XQTS3TestSetParserActor
import org.exist.xqts.runner.qt3.XQTS3TestSetParserActor.ParseTestSet
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.Await
import scala.concurrent.duration._

class AssertionAndParserBugfixSpec extends AnyWordSpec with Matchers {

  "XQTS3TestSetParserActor assertion stack" should {

    "handle <not> nested inside <all-of>" in {
      val s0 = Stack.empty[Result]
      val s1 = XQTS3TestSetParserActor.addAssertion(s0)(AllOf(List.empty))
      val s2 = XQTS3TestSetParserActor.addAssertion(s1)(Not())
      val s3 = XQTS3TestSetParserActor.addAssertion(s2)(SerializationMatches(Left("foo"), None))
      val s4 = XQTS3TestSetParserActor.stepOutAssertions(s3)
      val s5 = XQTS3TestSetParserActor.addAssertion(s4)(AssertEq("1"))
      val s6 = XQTS3TestSetParserActor.stepOutAssertions(s5)

      s6.peek shouldBe AllOf(List(
        Not(Some(SerializationMatches(Left("foo"), None))),
        AssertEq("1")
      ))
    }

    "handle <not> nested inside <any-of>" in {
      val s0 = Stack.empty[Result]
      val s1 = XQTS3TestSetParserActor.addAssertion(s0)(AnyOf(List.empty))
      val s2 = XQTS3TestSetParserActor.addAssertion(s1)(Not())
      val s3 = XQTS3TestSetParserActor.addAssertion(s2)(AssertTrue)
      val s4 = XQTS3TestSetParserActor.stepOutAssertions(s3)
      val s5 = XQTS3TestSetParserActor.addAssertion(s4)(AssertFalse)
      val s6 = XQTS3TestSetParserActor.stepOutAssertions(s5)

      s6.peek shouldBe AnyOf(List(
        Not(Some(AssertTrue)),
        AssertFalse
      ))
    }

    "handle <all-of> nested inside <not>" in {
      val s0 = Stack.empty[Result]
      val s1 = XQTS3TestSetParserActor.addAssertion(s0)(Not())
      val s2 = XQTS3TestSetParserActor.addAssertion(s1)(AllOf(List.empty))
      val s3 = XQTS3TestSetParserActor.addAssertion(s2)(AssertEq("1"))
      val s4 = XQTS3TestSetParserActor.addAssertion(s3)(AssertEq("2"))
      val s5 = XQTS3TestSetParserActor.stepOutAssertions(s4)
      val s6 = XQTS3TestSetParserActor.stepOutAssertions(s5)

      s6.peek shouldBe Not(Some(AllOf(List(AssertEq("1"), AssertEq("2")))))
    }

    "handle <not> nested inside <not>" in {
      val s0 = Stack.empty[Result]
      val s1 = XQTS3TestSetParserActor.addAssertion(s0)(Not())
      val s2 = XQTS3TestSetParserActor.addAssertion(s1)(Not())
      val s3 = XQTS3TestSetParserActor.addAssertion(s2)(AssertTrue)
      val s4 = XQTS3TestSetParserActor.stepOutAssertions(s3)
      val s5 = XQTS3TestSetParserActor.stepOutAssertions(s4)

      s5.peek shouldBe Not(Some(Not(Some(AssertTrue))))
    }

    "handle top-level <not>" in {
      val s0 = Stack.empty[Result]
      val s1 = XQTS3TestSetParserActor.addAssertion(s0)(Not())
      val s2 = XQTS3TestSetParserActor.addAssertion(s1)(AssertTrue)
      val s3 = XQTS3TestSetParserActor.stepOutAssertions(s2)

      s3.peek shouldBe Not(Some(AssertTrue))
    }
  }

  "XQTS3TestSetParserActor XML parsing" should {

    "parse empty <test/> as Some(Left(\"\")) and parse nested <not> assertions" in {
      val xml =
        """<?xml version="1.0" encoding="UTF-8"?>
          |<test-set xmlns="http://www.w3.org/2010/09/qt-fots-catalog" name="bug90-set">
          |  <test-case name="empty-self-closing">
          |    <test/>
          |    <result><error code="XPST0003"/></result>
          |  </test-case>
          |  <test-case name="empty-pair">
          |    <test></test>
          |    <result><error code="XPST0003"/></result>
          |  </test-case>
          |  <test-case name="nested-not-in-all-of">
          |    <test>1</test>
          |    <result>
          |      <all-of>
          |        <not><serialization-matches>foo</serialization-matches></not>
          |        <assert-eq>1</assert-eq>
          |      </all-of>
          |    </result>
          |  </test-case>
          |  <test-case name="nested-all-of-in-not">
          |    <test>1</test>
          |    <result>
          |      <not>
          |        <all-of>
          |          <assert-eq>1</assert-eq>
          |          <assert-eq>2</assert-eq>
          |        </all-of>
          |      </not>
          |    </result>
          |  </test-case>
          |</test-set>
          |""".stripMargin

      val tempFile: Path = Files.createTempFile("xqts-bug90-", ".xml")
      val system = ActorSystem("assertion-and-parser-bugfix-spec")
      try {
        Files.write(tempFile, xml.getBytes(StandardCharsets.UTF_8))
        val captured = new LinkedBlockingQueue[RunTestCase]()
        val done = new LinkedBlockingQueue[Boolean]()

        val runnerProbe = system.actorOf(Props(new Actor {
          override def receive: Receive = {
            case msg: RunTestCase => captured.offer(msg)
          }
        }))
        val managerProbe = system.actorOf(Props(new Actor {
          override def receive: Receive = {
            case _: ParsedTestSet => done.offer(true)
          }
        }))

        val parser = system.actorOf(Props(new XQTS3TestSetParserActor(4096, runnerProbe)))
        parser ! ParseTestSet(
          testSetRef = TestSetRef(XQTS_3_1, "bug90-set", tempFile),
          testCases = Left(Set.empty),
          features = Set.empty,
          specs = Set(Spec.XQ31),
          xmlVersions = Set(XmlVersion.XML10),
          xsdVersions = Set(XsdVersion.XSD10),
          excludeTestCases = Set.empty,
          globalEnvironments = Map.empty,
          manager = managerProbe
        )

        Option(done.poll(10, TimeUnit.SECONDS)) shouldBe Some(true)

        val casesByName = Iterator.continually(captured.poll(1, TimeUnit.SECONDS))
          .takeWhile(_ != null)
          .map(msg => msg.testCase.name -> msg.testCase)
          .toMap

        casesByName.keySet shouldBe Set("empty-self-closing", "empty-pair", "nested-not-in-all-of", "nested-all-of-in-not")
        casesByName("empty-self-closing").test shouldBe Some(Left(""))
        casesByName("empty-pair").test shouldBe Some(Left(""))
        casesByName("nested-not-in-all-of").result shouldBe Some(AllOf(List(
          Not(Some(SerializationMatches(Left("foo"), None))),
          AssertEq("1")
        )))
        casesByName("nested-all-of-in-not").result shouldBe Some(Not(Some(AllOf(List(
          AssertEq("1"),
          AssertEq("2")
        )))))
      } finally {
        Await.ready(system.terminate(), 10.seconds)
        Files.deleteIfExists(tempFile)
      }
    }
  }

  "ExistTypeDescription" should {

    def parseType(expr: String): AssertTypeParser.TypeNode.ExistTypeDescription =
      AssertTypeParser.parse(expr).get.asExistTypeDescription

    "accept empty-sequence() for empty-sequence() and ?/* cardinalities" in {
      parseType("empty-sequence()").matchesEmptySequence shouldBe true
      parseType("item()?").matchesEmptySequence shouldBe true
      parseType("item()*").matchesEmptySequence shouldBe true
      parseType("xs:string?").matchesEmptySequence shouldBe true
      parseType("xs:string*").matchesEmptySequence shouldBe true
      parseType("xs:integer?").matchesEmptySequence shouldBe true
      parseType("map(*)?").matchesEmptySequence shouldBe true
      parseType("array(*)*").matchesEmptySequence shouldBe true
      WildcardExistTypeDescription.matchesEmptySequence shouldBe true
    }

    "reject empty-sequence() for exactly-one and one-or-more cardinalities" in {
      parseType("item()").matchesEmptySequence shouldBe false
      parseType("item()+").matchesEmptySequence shouldBe false
      parseType("xs:string").matchesEmptySequence shouldBe false
      parseType("xs:string+").matchesEmptySequence shouldBe false
      parseType("element()").matchesEmptySequence shouldBe false
    }

    "match sequence cardinalities accurately" in {
      val zeroOrOne = parseType("xs:string?")
      zeroOrOne.matchesCardinality(0) shouldBe true
      zeroOrOne.matchesCardinality(1) shouldBe true
      zeroOrOne.matchesCardinality(2) shouldBe false

      val zeroOrMore = parseType("xs:string*")
      zeroOrMore.matchesCardinality(0) shouldBe true
      zeroOrMore.matchesCardinality(1) shouldBe true
      zeroOrMore.matchesCardinality(5) shouldBe true

      val oneOrMore = parseType("xs:string+")
      oneOrMore.matchesCardinality(0) shouldBe false
      oneOrMore.matchesCardinality(1) shouldBe true
      oneOrMore.matchesCardinality(3) shouldBe true

      val exactlyOne = parseType("xs:string")
      exactlyOne.matchesCardinality(0) shouldBe false
      exactlyOne.matchesCardinality(1) shouldBe true
      exactlyOne.matchesCardinality(2) shouldBe false
    }
  }

  "AssertTypeParser" should {

    "parse explicit function types with parameters, return type, and cardinality" in {
      val parsed = AssertTypeParser.parse("function(xs:integer, xs:string?) as xs:boolean+").get
      parsed shouldBe AssertTypeParser.ExplicitFunctionTypeNode(
        typeParameters = Some(AssertTypeParser.ParametersNode(Seq(
          AssertTypeParser.ExplicitNonFunctionTypeNode(AssertTypeParser.TypeNameNode(Some("xs"), "integer"), None, None),
          AssertTypeParser.ExplicitNonFunctionTypeNode(
            AssertTypeParser.TypeNameNode(Some("xs"), "string"),
            None,
            Some(AssertTypeParser.CardinalityNode(AssertTypeParser.TypeCardinality.`?`))
          )
        ))),
        returnType = Some(AssertTypeParser.ExplicitNonFunctionTypeNode(
          AssertTypeParser.TypeNameNode(Some("xs"), "boolean"),
          None,
          Some(AssertTypeParser.CardinalityNode(AssertTypeParser.TypeCardinality.`+`))
        )),
        cardinality = None
      )
    }

    "parse wildcard function and map types with all cardinalities" in {
      AssertTypeParser.parse("xs:function(*)*").get shouldBe AssertTypeParser.ExplicitFunctionTypeNode(
        typeParameters = Some(AssertTypeParser.ParametersNode(Seq(AssertTypeParser.WildcardTypeNode))),
        returnType = None,
        cardinality = Some(AssertTypeParser.CardinalityNode(AssertTypeParser.TypeCardinality.`*`))
      )

      AssertTypeParser.parse("map(xs:string, xs:integer)?").get shouldBe AssertTypeParser.ExplicitNonFunctionTypeNode(
        name = AssertTypeParser.TypeNameNode(None, "map"),
        typeParameters = Some(AssertTypeParser.ParametersNode(Seq(
          AssertTypeParser.ExplicitNonFunctionTypeNode(AssertTypeParser.TypeNameNode(Some("xs"), "string"), None, None),
          AssertTypeParser.ExplicitNonFunctionTypeNode(AssertTypeParser.TypeNameNode(Some("xs"), "integer"), None, None)
        ))),
        cardinality = Some(AssertTypeParser.CardinalityNode(AssertTypeParser.TypeCardinality.`?`))
      )
    }
  }
}
