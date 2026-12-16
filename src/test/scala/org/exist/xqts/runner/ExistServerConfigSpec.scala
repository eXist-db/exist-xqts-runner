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

import java.nio.file.Files

import org.exist.repo.AutoDeploymentTrigger.AUTODEPLOY_PROPERTY
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ExistServerConfigSpec extends AnyWordSpec with Matchers {

  "ExistServer.configFile" should {

    "accept an existing regular file" in {
      val file = Files.createTempFile("exist-conf", ".xml")
      try {
        ExistServer.configFile(Some(file)) shouldBe Right(file)
      } finally {
        Files.deleteIfExists(file)
      }
    }

    "reject a directory" in {
      val dir = Files.createTempDirectory("exist-conf-dir")
      try {
        ExistServer.configFile(Some(dir)).isLeft shouldBe true
      } finally {
        Files.deleteIfExists(dir)
      }
    }

    "reject a non-existent path" in {
      val dir = Files.createTempDirectory("exist-conf-missing")
      try {
        ExistServer.configFile(Some(dir.resolve("conf.xml"))).isLeft shouldBe true
      } finally {
        Files.deleteIfExists(dir)
      }
    }
  }

  "EmbeddedDatabase" should {

    "restore exist.autodeploy when start() fails" in {
      val previous = Option(System.getProperty(AUTODEPLOY_PROPERTY))
      val missingDir = Files.createTempDirectory("exist-missing-conf")
      try {
        val initialAutoDeploy = "on"
        System.setProperty(AUTODEPLOY_PROPERTY, initialAutoDeploy)
        val db = new EmbeddedDatabase(missingDir.resolve("nonexistent.xml"))
        an[Exception] should be thrownBy db.start()
        System.getProperty(AUTODEPLOY_PROPERTY) shouldBe initialAutoDeploy
      } finally {
        previous match {
          case Some(v) => System.setProperty(AUTODEPLOY_PROPERTY, v)
          case None => System.clearProperty(AUTODEPLOY_PROPERTY)
        }
        Files.deleteIfExists(missingDir)
      }
    }
  }
}
