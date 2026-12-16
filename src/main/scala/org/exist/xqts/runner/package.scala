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

import com.fasterxml.aalto.{AsyncInputFeeder, AsyncXMLStreamReader}

import javax.xml.XMLConstants

/**
 * Enumeration of XQTS versions.
 *
 * @author Adam Retter <adam@evolvedbinary.com>
 */
enum XQTSVersion {
  case XQTS_1_0, XQTS_3_0, XQTS_3_1, XQTS_HEAD, XQTS_FTTS_1_0, XQTS_QT4
}

/** Package-level aliases so existing call sites can keep using bare version names. */
export XQTSVersion.{XQTS_1_0, XQTS_3_0, XQTS_3_1, XQTS_HEAD, XQTS_FTTS_1_0, XQTS_QT4}

object XQTSVersion {

  /**
   * Gets an XQTS version from a string representation.
   *
   * @param s the XQTS version string.
   * @return the XQTS Version.
   */
  @throws[IllegalArgumentException]
  def from(s: String): XQTSVersion = {
    s match {
      case "1.0" | "1" => XQTSVersion.XQTS_1_0
      case "3.0" | "3" => XQTSVersion.XQTS_3_0
      case "3.1" | "31" => XQTSVersion.XQTS_3_1
      case "head" | "HEAD" => XQTSVersion.XQTS_HEAD
      case "ftts" | "FTTS" | "XQFTTS" | "xqftts" => XQTSVersion.XQTS_FTTS_1_0
      case "qt4" | "QT4" => XQTSVersion.XQTS_QT4
      case _ => throw new IllegalArgumentException(s"No such XQTS version: $s")
    }
  }

  /**
   * Gets an XQTS version from an integer representation.
   *
   * @param i the XQTS version number.
   * @return the XQTS Version.
   */
  @throws[IllegalArgumentException]
  def from(i: Int): XQTSVersion = {
    i match {
      case 1 => XQTSVersion.XQTS_1_0
      case 3 => XQTSVersion.XQTS_3_0
      case 31 => XQTSVersion.XQTS_3_1
      case -1 => XQTSVersion.XQTS_HEAD
      case -3 => XQTSVersion.XQTS_FTTS_1_0
      case -2 => XQTSVersion.XQTS_QT4
      case _ => throw new IllegalArgumentException(s"No such XQTS version: $i")
    }
  }

  /**
   * Gets an XQTS version from a numeric representation.
   *
   * @param f the XQTS version number.
   * @return the XQTS Version.
   */
  @throws[IllegalArgumentException]
  def from(f: Float): XQTSVersion = {
    f match {
      case 1 | 1.0f => XQTSVersion.XQTS_1_0
      case 3 | 3.0f => XQTSVersion.XQTS_3_0
      case 3.1f => XQTSVersion.XQTS_3_1
      case -1 => XQTSVersion.XQTS_HEAD
      case -3 => XQTSVersion.XQTS_FTTS_1_0
      case -2 => XQTSVersion.XQTS_QT4
      case _ => throw new IllegalArgumentException(s"No such XQTS version: $f")
    }
  }

  /**
   * Gets the XQTS version label string.
   *
   * @param xqtsVersion the XQTS version.
   * @return the XQTS version label string.
   */
  def label(xqtsVersion: XQTSVersion): String = {
    xqtsVersion match {
      case XQTSVersion.XQTS_1_0 => "XQTS_1_0"
      case XQTSVersion.XQTS_3_0 => "XQTS_3_0"
      case XQTSVersion.XQTS_3_1 => "XQTS_3_1"
      case XQTSVersion.XQTS_HEAD => "XQTS_HEAD"
      case XQTSVersion.XQTS_FTTS_1_0 => "XQTS_FTTS_1_0"
      case XQTSVersion.XQTS_QT4 => "XQTS_QT4"
    }
  }

  /**
   * Gets the XQTS version name string.
   *
   * @param xqtsVersion the XQTS version.
   * @return the XQTS version name string.
   */
  def toVersionName(xqtsVersion: XQTSVersion): String = {
    xqtsVersion match {
      case XQTSVersion.XQTS_1_0 => "1.0"
      case XQTSVersion.XQTS_3_0 => "3.0"
      case XQTSVersion.XQTS_3_1 => "3.1"
      case XQTSVersion.XQTS_HEAD => "HEAD"
      case XQTSVersion.XQTS_FTTS_1_0 => "FTTS"
      case XQTSVersion.XQTS_QT4 => "QT4"
    }
  }
}

/**
 * Adds some convenience methods to [[AsyncXMLStreamReader]].
 */
extension [F <: AsyncInputFeeder](asyncXmlStreamReader: AsyncXMLStreamReader[F]) {
  def getAttributeValue(localName: String): String =
    asyncXmlStreamReader.getAttributeValue(XMLConstants.NULL_NS_URI, localName)

  def getAttributeValueOpt(localName: String): Option[String] =
    Option(asyncXmlStreamReader.getAttributeValue(XMLConstants.NULL_NS_URI, localName))

  def getAttributeValueOptNE(localName: String): Option[String] =
    getAttributeValueOpt(localName).filter(_.nonEmpty)
}
