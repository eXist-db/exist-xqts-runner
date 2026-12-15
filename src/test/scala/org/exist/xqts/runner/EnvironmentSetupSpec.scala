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

import java.io.Reader
import java.net.URI
import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII, UTF_8}

import org.exist.xqts.runner.XQTSParserActor.{Collation, Environment}
import org.exist.xquery.{ErrorCodes, XPathException}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class EnvironmentSetupSpec extends AnyWordSpec with Matchers {

  private def readAll(reader: Reader): String = {
    val sb = new StringBuilder()
    val buf = new Array[Char](256)
    var n = reader.read(buf)
    while (n != -1) {
      sb.appendAll(buf, 0, n)
      n = reader.read(buf)
    }
    reader.close()
    sb.toString()
  }

  "ExistConnection.decodeTextResource" should {

    "decode valid UTF-8 and ISO-8859-1 text resources" in {
      val utf8Bytes = "Größe: 42".getBytes(UTF_8)
      readAll(ExistConnection.decodeTextResource("http://example.org/utf8.txt", utf8Bytes, UTF_8)) shouldBe "Größe: 42"

      val latin1Bytes = "Größe: 42".getBytes(ISO_8859_1)
      readAll(ExistConnection.decodeTextResource("http://example.org/latin1.txt", latin1Bytes, ISO_8859_1)) shouldBe "Größe: 42"
    }

    "raise FOUT1190 on malformed UTF-8 byte sequences instead of substituting U+FFFD" in {
      val invalidUtf8 = Array[Byte](0x80.toByte, 0xFF.toByte)
      val ex = intercept[XPathException] {
        ExistConnection.decodeTextResource("http://example.org/bad-utf8.txt", invalidUtf8, UTF_8)
      }
      ex.getErrorCode shouldBe ErrorCodes.FOUT1190
    }

    "raise FOUT1190 on truncated UTF-8 multibyte sequences" in {
      val truncatedUtf8 = Array[Byte](0xC3.toByte)
      val ex = intercept[XPathException] {
        ExistConnection.decodeTextResource("http://example.org/truncated.txt", truncatedUtf8, UTF_8)
      }
      ex.getErrorCode shouldBe ErrorCodes.FOUT1190
    }

    "reject Latin-1 umlaut bytes when decoded strictly as UTF-8 or US-ASCII" in {
      val latin1Umlaut = Array[Byte](0xE4.toByte)
      readAll(ExistConnection.decodeTextResource("http://example.org/umlaut.txt", latin1Umlaut, ISO_8859_1)) shouldBe "ä"

      val utf8Ex = intercept[XPathException] {
        ExistConnection.decodeTextResource("http://example.org/umlaut.txt", latin1Umlaut, UTF_8)
      }
      utf8Ex.getErrorCode shouldBe ErrorCodes.FOUT1190

      val asciiEx = intercept[XPathException] {
        ExistConnection.decodeTextResource("http://example.org/umlaut.txt", latin1Umlaut, US_ASCII)
      }
      asciiEx.getErrorCode shouldBe ErrorCodes.FOUT1190
    }

    "strip a leading UTF-8 BOM and reject non-XML characters with FOUT1190" in {
      val utf8WithBom = Array[Byte](0xEF.toByte, 0xBB.toByte, 0xBF.toByte, 'h', 'i')
      readAll(ExistConnection.decodeTextResource("http://example.org/bom.txt", utf8WithBom, UTF_8)) shouldBe "hi"

      val nonXmlChar = Array[Byte](0xEF.toByte, 0xBB.toByte, 0xBF.toByte, 0x00.toByte)
      val ex = intercept[XPathException] {
        ExistConnection.decodeTextResource("http://example.org/nul.txt", nonXmlChar, UTF_8)
      }
      ex.getErrorCode shouldBe ErrorCodes.FOUT1190
    }
  }

  "ExistConnection.unwrapParsedDocument" should {

    "return the parsed document for well-formed XML" in {
      val validXml = "<root><item>ok</item></root>".getBytes(UTF_8)
      val doc = ExistConnection.unwrapParsedDocument("http://example.org/good.xml", SAXParser.parseXml(validXml))
      doc.getDocumentElement.getLocalName shouldBe "root"
    }

    "raise FODC0002 for malformed XML documents" in {
      val malformedXml = "<root><unclosed></root>".getBytes(UTF_8)
      val ex = intercept[XPathException] {
        ExistConnection.unwrapParsedDocument("http://example.org/bad.xml", SAXParser.parseXml(malformedXml))
      }
      ex.getErrorCode shouldBe ErrorCodes.FODC0002
    }

    "raise FODC0002 for invalid UTF-8 bytes in XML (such as InvalidUmlaut.xml)" in {
      val invalidXmlBytes = Array[Byte]('<', 'a', '>', 0xE4.toByte, '<', '/', 'a', '>')
      val ex = intercept[XPathException] {
        ExistConnection.unwrapParsedDocument("http://example.org/InvalidUmlaut.xml", SAXParser.parseXml(invalidXmlBytes))
      }
      ex.getErrorCode shouldBe ErrorCodes.FODC0002
    }
  }

  "ExistConnection.defaultCollationUri" should {

    val collationUri = new URI("http://www.w3.org/2005/xpath-functions/collation/html-ascii-case-insensitive")

    "return the collation URI when default is true" in {
      val env = Environment(name = "c1", collation = Some(Collation(collationUri, default = true)))
      ExistConnection.defaultCollationUri(Some(env)) shouldBe Some(collationUri.toString)
    }

    "return None when default is false or collation is absent" in {
      val nonDefaultEnv = Environment(name = "c2", collation = Some(Collation(collationUri, default = false)))
      ExistConnection.defaultCollationUri(Some(nonDefaultEnv)) shouldBe None

      val noCollationEnv = Environment(name = "c3")
      ExistConnection.defaultCollationUri(Some(noCollationEnv)) shouldBe None
      ExistConnection.defaultCollationUri(None) shouldBe None
    }
  }
}
