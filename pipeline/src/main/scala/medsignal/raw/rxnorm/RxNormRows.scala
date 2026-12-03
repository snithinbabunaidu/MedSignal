package medsignal.raw.rxnorm

/** One name of one concept. Row of `raw.rxnorm_names`, one per line of `RXNCONSO.RRF`.
  *
  * @param rxcui
  *   the concept (column `RXCUI`)
  * @param tty
  *   the term type of this name, for example `IN`, `BN`, `SCD` (column `TTY`)
  * @param name
  *   the name exactly as written in the file (column `STR`)
  * @param sab
  *   the source vocabulary of this name, for example `RXNORM` (column `SAB`)
  */
final case class RxNormName(rxcui: String, tty: String, name: String, sab: String)

/** A concept and one ingredient it leads to. Row of `raw.rxnorm_ingredient_map`.
  *
  * @param rxcui
  *   a brand, salt or product concept, or an ingredient itself
  * @param ingredientRxcui
  *   always a concept of term type `IN`
  * @param tty
  *   the term type of `rxcui`
  */
final case class RxNormIngredientMap(rxcui: String, ingredientRxcui: String, tty: String)

/** One class of one formulary ingredient. Row of `raw.rxclass`. */
final case class RxClassMember(rxcui: String, classId: String, className: String)
