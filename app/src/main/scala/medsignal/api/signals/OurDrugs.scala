package medsignal.api.signals

import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.Codec
import medsignal.api.Database

/** The site's own drug list, set against the drugs the signals cover.
  *
  * @param drugs
  *   the covered drugs of the list, by rxcui
  * @param names
  *   their names
  * @param missing
  *   the names on the list that match no drug of the signals: nothing is known about them
  * @param ndcOnly
  *   lines with neither a name nor a drug id, which cannot be matched
  */
final case class OurDrugs(drugs: List[String], names: List[String], missing: List[String], ndcOnly: Int)
    derives Codec.AsObject

object OurDrugs:

  /** A line of the list: its name and its rxcui. */
  type Line = (Option[String], Option[String])

  /** In words, so that `METFORMIN HCL 500 MG TAB` holds `metformin` and `aspirinum` does not hold `aspirin`.
    */
  private def words(text: String): String =
    text.toLowerCase.split("[^\\p{L}\\p{N}]+").filter(_.nonEmpty).mkString(" ", " ", " ")

  /** A line is a drug when its rxcui is the drug's, or when its name holds the drug's name. A line of a
    * combination is every drug it names.
    */
  def matched(lines: List[Line], drugs: List[(String, String)]): OurDrugs =
    val known = drugs.map((rxcui, name) => (rxcui, name, words(name))).filter(_._3.trim.nonEmpty)
    val found = lines.distinct.map { (name, rxcui) =>
      val text = name.fold("")(words)
      (name, known.filter((id, _, drug) => rxcui.contains(id) || text.contains(drug)))
    }
    val ours = found.flatMap(_._2).distinct.sortBy(_._2)
    OurDrugs(
      ours.map(_._1),
      ours.map(_._2),
      found.collect { case (Some(name), Nil) if name.trim.nonEmpty => name.trim }.distinct.sorted,
      lines.count((name, rxcui) => name.forall(_.isBlank) && rxcui.isEmpty)
    )

  /** None while the site has uploaded no list, or no signals are loaded: then every drug counts. */
  val read: ConnectionIO[Option[OurDrugs]] =
    Database.tablesExist("site_formulary", "drug").flatMap {
      case false => Option.empty[OurDrugs].pure[ConnectionIO]
      case true  =>
        (
          sql"SELECT name, rxcui FROM site_formulary".query[Line].to[List],
          sql"SELECT rxcui, name FROM drug".query[(String, String)].to[List]
        ).mapN((lines, drugs) => Option.when(lines.nonEmpty && drugs.nonEmpty)(matched(lines, drugs)))
    }
