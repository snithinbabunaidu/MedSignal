package medsignal.labeltext.matcher

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream}

import scala.util.Using

import medsignal.labeltext.dictionary.DictionaryEntry
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class TrieSpec extends AnyFlatSpec with should.Matchers {

  private val entries = Seq(
    DictionaryEntry(Seq("KIDNEY", "INJURY"), "KIDNEY INJURY", "faers"),
    DictionaryEntry(Seq("ACUT", "KIDNEY", "INJURY"), "ACUTE KIDNEY INJURY", "faers"),
    DictionaryEntry(Seq("RASH"), "RASH", "faers")
  )

  behavior of "Trie"

  it should "find a term at the end of its key path" in {
    val trie = Trie.build(entries)
    trie.lookup(Seq("KIDNEY", "INJURY")) shouldBe Some("KIDNEY INJURY")
    trie.lookup(Seq("ACUT", "KIDNEY", "INJURY")) shouldBe Some("ACUTE KIDNEY INJURY")
    trie.lookup(Seq("ACUT", "KIDNEY")) shouldBe None
    trie.lookup(Seq("RASH")) shouldBe Some("RASH")
    trie.lookup(Seq("ITCH")) shouldBe None
  }

  it should "ignore empty keys and keep the first entry of a key" in {
    val trie = Trie.build(
      DictionaryEntry(Nil, "EMPTY", "faers") +: entries :+ DictionaryEntry(Seq("RASH"), "OTHER", "faers")
    )
    trie.root.term shouldBe None
    trie.lookup(Seq("RASH")) shouldBe Some("RASH")
  }

  it should "survive Java serialization" in {
    val trie = Trie.build(entries)
    val bytes = new ByteArrayOutputStream()
    Using.resource(new ObjectOutputStream(bytes))(_.writeObject(trie))
    val back =
      Using.resource(new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray)))(_.readObject())
    back shouldBe trie
    back.asInstanceOf[Trie].lookup(Seq("ACUT", "KIDNEY", "INJURY")) shouldBe Some("ACUTE KIDNEY INJURY")
  }
}
