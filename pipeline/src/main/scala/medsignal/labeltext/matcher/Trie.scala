package medsignal.labeltext.matcher

import medsignal.labeltext.dictionary.DictionaryEntry

/** A node of the token trie; `term` is set where a dictionary key ends. */
final case class TrieNode(children: Map[String, TrieNode], term: Option[String]) {

  def child(token: String): Option[TrieNode] = children.get(token)
}

/** An immutable trie over normalized tokens. Built on the driver and broadcast. */
final case class Trie(root: TrieNode) {

  /** The term whose key is exactly `key`. */
  def lookup(key: Seq[String]): Option[String] =
    key.foldLeft(Option(root))((node, token) => node.flatMap(_.child(token))).flatMap(_.term)
}

object Trie {

  val empty: Trie = Trie(TrieNode(Map.empty, None))

  /** Folds the entries into the tree. An empty key is ignored; the first entry for a key wins (the dictionary
    * already holds one entry per key).
    */
  def build(entries: Seq[DictionaryEntry]): Trie =
    Trie(entries.filter(_.key.nonEmpty).foldLeft(empty.root)((root, e) => insert(root, e.key.toList, e.term)))

  private def insert(node: TrieNode, key: List[String], term: String): TrieNode = key match {
    case Nil           => if (node.term.isDefined) node else node.copy(term = Some(term))
    case token :: rest =>
      val next = node.children.getOrElse(token, TrieNode(Map.empty, None))
      node.copy(children = node.children.updated(token, insert(next, rest, term)))
  }
}
