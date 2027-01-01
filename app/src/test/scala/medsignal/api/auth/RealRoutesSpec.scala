package medsignal.api.auth

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.implicits.*
import medsignal.api.{ApiSpecBase, Routes}
import medsignal.api.web.StaticRoutes
import org.http4s.*

/** The app as `Main` composes it: the guard in front of the real routes, then the real pages. */
class RealRoutesSpec extends ApiSpecBase:

  Routes.ensureTables.transact(xa).unsafeRunSync()

  override def app: HttpApp[IO] =
    SecurityHeaders((Auth.protect(xa)(Routes.api(xa)) <+> StaticRoutes.routes).orNotFound)

  private def status(path: String): Status =
    app.run(Request[IO](Method.GET, Uri.unsafeFromString(path))).unsafeRunSync().status

  "the composed app" should "serve pages openly and keep the api closed" in {
    List("/", "/login.html", "/admin.html", "/js/login.js", "/css/auth.css").foreach { path =>
      withClue(path)(status(path) shouldBe Status.Ok)
    }
    status("/nothing.html") shouldBe Status.NotFound
    List("/api/recalls", "/api/triage", "/api/site", "/api/cases", "/api/nothing").foreach { path =>
      withClue(path)(status(path) shouldBe Status.Unauthorized)
    }
  }
