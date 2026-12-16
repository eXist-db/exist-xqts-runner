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

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ChecksumSpec extends AnyWordSpec with Matchers {

  // SHA-256 of UTF-8 "hello world"
  private val helloWorldSha256 = "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9"

  "Checksum.checksumHex" should {

    "compute a lowercase hexadecimal SHA-256 digest" in {
      val file = Files.createTempFile("checksum-spec", ".txt")
      try {
        Files.writeString(file, "hello world", StandardCharsets.UTF_8)
        Checksum.checksumHex(file, Checksum.SHA256) shouldBe Right(helloWorldSha256)
      } finally {
        Files.deleteIfExists(file)
      }
    }
  }

  "XQTSRunner.verifySha256" should {

    "accept a file matching the expected lowercase SHA-256" in {
      val file = Files.createTempFile("verify-sha256-ok", ".txt")
      try {
        Files.writeString(file, "hello world", StandardCharsets.UTF_8)
        XQTSRunner.verifySha256(file, helloWorldSha256) shouldBe Right(file)
      } finally {
        Files.deleteIfExists(file)
      }
    }

    "accept a file matching the expected uppercase SHA-256" in {
      val file = Files.createTempFile("verify-sha256-upper", ".txt")
      try {
        Files.writeString(file, "hello world", StandardCharsets.UTF_8)
        XQTSRunner.verifySha256(file, helloWorldSha256.toUpperCase) shouldBe Right(file)
      } finally {
        Files.deleteIfExists(file)
      }
    }

    "reject a file whose SHA-256 does not match and report hexadecimal digests" in {
      val file = Files.createTempFile("verify-sha256-bad", ".txt")
      try {
        Files.writeString(file, "hello world", StandardCharsets.UTF_8)
        val expected = "0" * 64
        val result = XQTSRunner.verifySha256(file, expected)
        result.isLeft shouldBe true
        result.left.toOption.get shouldBe a[IOException]
        result.left.toOption.get.getMessage shouldBe s"Downloaded file checksum is: $helloWorldSha256 but expected $expected"
      } finally {
        Files.deleteIfExists(file)
      }
    }

    "skip verification when the expected SHA-256 is empty" in {
      val file = Files.createTempFile("verify-sha256-skip", ".txt")
      try {
        XQTSRunner.verifySha256(file, "") shouldBe Right(file)
      } finally {
        Files.deleteIfExists(file)
      }
    }
  }
}
