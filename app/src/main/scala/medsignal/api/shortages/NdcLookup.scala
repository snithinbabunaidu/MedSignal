package medsignal.api.shortages

import cats.effect.IO
import doobie.Transactor
import io.circe.Codec

/** What the FDA's NDC directory says about a product. `ndc9` is the labeler and product, nine digits. */
final case class NdcProduct(
    ndc9: String,
    brandName: Option[String],
    genericName: Option[String],
    labeler: Option[String],
    strength: Option[String],
    dosageForm: Option[String],
    route: Option[String]
) derives Codec.AsObject

/** The product behind an 11-digit NDC, from the table `ndc_product` or else from openFDA, which is then kept.
  * Nothing when it is unknown or openFDA cannot be reached: callers must work without it.
  */
object NdcLookup:

  def product(xa: Transactor[IO], ndc11: String): IO[Option[NdcProduct]] =
    product(NdcDirectory.default, xa, ndc11)

  def product(directory: NdcDirectory, xa: Transactor[IO], ndc11: String): IO[Option[NdcProduct]] =
    Ndc.eleven(ndc11) match
      case None       => IO.pure(None)
      case Some(full) =>
        directory
          .lookup(xa, full.take(9), Some(full))
          .map {
            case Lookup.Found(listing) => Some(listing.view)
            case _                     => None
          }
          .handleError(_ => None)
