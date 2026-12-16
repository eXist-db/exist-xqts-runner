/*
 * Copyright (C) 2026  The eXist Project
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

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.zip.{ZipEntry, ZipOutputStream}

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.util.Using

class UnzipSpec extends AnyWordSpec with Matchers {

  private def createZip(entries: (String, String)*): Path = {
    val zipPath = Files.createTempFile("unzip-spec", ".zip")
    Using.resource(new ZipOutputStream(Files.newOutputStream(zipPath))) { zos =>
      for ((name, content) <- entries) {
        zos.putNextEntry(new ZipEntry(name))
        if (!name.endsWith("/")) {
          zos.write(content.getBytes(StandardCharsets.UTF_8))
        }
        zos.closeEntry()
      }
    }
    zipPath
  }

  private def deleteRecursively(path: Path): Unit = {
    if (Files.exists(path)) {
      if (Files.isDirectory(path)) {
        Using.resource(Files.list(path)) { stream =>
          stream.forEach(deleteRecursively)
        }
      }
      Files.deleteIfExists(path)
    }
  }

  "Unzip.hasTopLevelDir" should {

    "return true when every entry lives under the expected directory" in {
      val zip = createZip(
        "QT3_1_0/catalog.xml" -> "<catalog/>",
        "QT3_1_0/fn/current-date.xml" -> "<test-set/>"
      )
      try {
        Unzip.hasTopLevelDir(zip, "QT3_1_0") shouldBe true
      } finally {
        Files.deleteIfExists(zip)
      }
    }

    "return false for a flat archive without the expected top-level directory" in {
      val zip = createZip(
        "XQFTTSCatalog.xml" -> "<test-suite/>",
        "Queries/XQuery/q1.xq" -> "1"
      )
      try {
        Unzip.hasTopLevelDir(zip, "XQFTTS_1_0_4") shouldBe false
      } finally {
        Files.deleteIfExists(zip)
      }
    }

    "return false for an empty archive" in {
      val zip = createZip()
      try {
        Unzip.hasTopLevelDir(zip, "QT3_1_0") shouldBe false
      } finally {
        Files.deleteIfExists(zip)
      }
    }
  }

  "XQTSRunner.resolveExtractDir" should {

    "extract prefixed archives into localDir directly" in {
      val zip = createZip("QT3_1_0/catalog.xml" -> "<catalog/>")
      val localDir = Files.createTempDirectory("xqts-extract-prefixed")
      try {
        val target = XQTSRunner.resolveExtractDir(zip, localDir, Some("QT3_1_0"))
        target shouldBe localDir
        Unzip.unzip(zip, target)
        Files.exists(localDir.resolve("QT3_1_0").resolve("catalog.xml")) shouldBe true
      } finally {
        Files.deleteIfExists(zip)
        deleteRecursively(localDir)
      }
    }

    "extract flat archives into localDir/<has-dir>" in {
      val zip = createZip(
        "XQFTTSCatalog.xml" -> "<test-suite/>",
        "Queries/XQuery/q1.xq" -> "1"
      )
      val localDir = Files.createTempDirectory("xqts-extract-flat")
      try {
        val target = XQTSRunner.resolveExtractDir(zip, localDir, Some("XQFTTS_1_0_4"))
        target shouldBe localDir.resolve("XQFTTS_1_0_4")
        Files.createDirectories(target)
        Unzip.unzip(zip, target)
        Files.exists(localDir.resolve("XQFTTS_1_0_4").resolve("XQFTTSCatalog.xml")) shouldBe true
        Files.exists(localDir.resolve("XQFTTS_1_0_4").resolve("Queries/XQuery/q1.xq")) shouldBe true
      } finally {
        Files.deleteIfExists(zip)
        deleteRecursively(localDir)
      }
    }

    "extract into localDir when hasDir is None" in {
      val zip = createZip("XQFTTSCatalog.xml" -> "<test-suite/>")
      val localDir = Files.createTempDirectory("xqts-extract-none")
      try {
        XQTSRunner.resolveExtractDir(zip, localDir, None) shouldBe localDir
      } finally {
        Files.deleteIfExists(zip)
        deleteRecursively(localDir)
      }
    }
  }
}
