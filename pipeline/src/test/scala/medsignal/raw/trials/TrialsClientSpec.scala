package medsignal.raw.trials

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import medsignal.raw.recalls.Http
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TrialsClientSpec extends AnyFlatSpec with Matchers {

  private def http(answer: PartialFunction[String, String]): Http = new Http {
    def get(url: String): Either[String, Array[Byte]] =
      answer.lift(url).map(_.getBytes(StandardCharsets.UTF_8)).toRight(s"unexpected $url")
  }

  private def client(answer: PartialFunction[String, String]) =
    new TrialsClient(http(answer), "https://fake", 2)
  private def newDir(): Path = Files.createTempDirectory("i9")

  private val paged: PartialFunction[String, String] = {
    case u if u.endsWith("pageToken=T%2B2") => """{"studies": [2]}"""
    case u if u.endsWith("pageToken=T1")    => """{"studies": [1], "nextPageToken": "T+2"}"""
    case u if !u.contains("pageToken")      => """{"nextPageToken" : "T1", "studies": [0]}"""
  }

  behavior of "TrialsClient"

  it should "follow nextPageToken until absent" in {
    val dir = newDir()
    client(paged).download("1", "x", dir, again = false) shouldBe Right(3)
    dir.resolve("1").toFile.list().toSet shouldBe Set("page-1.json", "page-2.json", "page-3.json", "_done")
    Files.readString(dir.resolve("1").resolve("page-3.json")) shouldBe """{"studies": [2]}"""
  }

  it should "encode an ingredient name with a space" in {
    client(paged).url("insulin glargine", None) should include("query.intr=insulin+glargine&")
  }

  it should "save an empty page for an ingredient with no studies" in {
    val dir = newDir()
    client { case _ => """{"studies":[]}""" }.download("1", "x", dir, again = false) shouldBe Right(1)
    Files.readString(dir.resolve("1").resolve("page-1.json")) shouldBe """{"studies":[]}"""
  }

  it should "skip an ingredient already marked done, unless asked again" in {
    val dir = newDir()
    client(paged).download("1", "x", dir, again = false)
    client(PartialFunction.empty).download("1", "x", dir, again = false) shouldBe Right(0)
    client { case _ => """{"studies":[]}""" }.download("1", "x", dir, again = true) shouldBe Right(1)
    dir.resolve("1").toFile.list().toSet shouldBe Set("page-1.json", "_done")
  }

  it should "not mark a download that failed" in {
    val dir = newDir()
    val half: PartialFunction[String, String] = { case u if !u.contains("pageToken") => paged(u) }
    client(half).download("1", "x", dir, again = false).isLeft shouldBe true
    Files.exists(dir.resolve("1").resolve("_done")) shouldBe false
  }
}
