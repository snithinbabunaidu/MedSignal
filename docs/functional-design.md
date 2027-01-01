# Functional design

How MedSignal uses functional programming, and what each idea buys in a system that has to be right. It is built into the base tasks, not added afterwards: it does not change what the system produces, it changes how sure we can be that it is correct.

The rule behind all of it: **pure functions in the middle, Spark and files at the edges.** Statistics, label matching, drug-name matching and change detection are plain Scala functions over case classes. Spark only moves data to and from them. A pure function can be tested with ScalaCheck in milliseconds, with no cluster.

```mermaid
flowchart LR
  subgraph Edge in
    R[Read files<br/>Spark, TableParser, XmlDoc]
  end
  subgraph Pure core
    V[Validate rows<br/>Either, Validated]
    C[Count<br/>Monoid]
    S[Score<br/>pure functions]
    L[Read labels<br/>pure matcher]
    J[Decide labeled or not<br/>Semilattice]
  end
  subgraph Edge out
    W[Write tables<br/>Delta]
    M[Run metrics<br/>Monoid]
  end
  R --> V --> C --> S --> J --> W
  V --> L --> J
  V -.rejects.-> W
  C -.-> M
  J -.-> M
```

## 1. Monoids: counting that can be split, merged and resumed

A signal starts from four numbers for a drug and reaction: cases with both, with the drug only, with the reaction only, with neither. Those counts form a **commutative monoid**: there is an empty value, and two values combine by adding fields. In the code this type is `TwoByTwo` (task G2).

```scala
final case class TwoByTwo(a: Long, b: Long, c: Long, d: Long)

object TwoByTwo {
  implicit val monoid: CommutativeMonoid[TwoByTwo] = new CommutativeMonoid[TwoByTwo] {
    val empty: TwoByTwo = TwoByTwo(0, 0, 0, 0)
    def combine(x: TwoByTwo, y: TwoByTwo): TwoByTwo =
      TwoByTwo(x.a + y.a, x.b + y.b, x.c + y.c, x.d + y.d)
  }
}
```

Three things follow from the laws, not from extra code:

| Law | What it guarantees here |
|---|---|
| Associative | Spark may group partial sums in any shape across executors and get the same total |
| Commutative | Row order and partition order cannot change a result |
| Identity | An empty partition or an empty quarter contributes nothing |

One generic Spark `Aggregator` is written once for any monoid and reused for every count in the pipeline:

```scala
class MonoidAggregator[A: Encoder](implicit m: Monoid[A]) extends Aggregator[A, A, A] {
  def zero: A = m.empty
  def reduce(acc: A, x: A): A = m.combine(acc, x)
  def merge(x: A, y: A): A = m.combine(x, y)
  def finish(acc: A): A = acc
  def bufferEncoder: Encoder[A] = implicitly
  def outputEncoder: Encoder[A] = implicitly
}
```

**Incremental runs and the backtest come from the same property.** If counts are stored per quarter, the total up to any quarter is a fold:

```scala
val asOf: Seq[TwoByTwo] = perQuarter.scanLeft(Monoid[TwoByTwo].empty)(_ |+| _).tail
```

- A new FAERS quarter can be one `combine` with the stored total instead of a recount (task C2, optional path; the full rebuild stays the reference).
- The backtest ("what would we have flagged in 2019 Q3?") is a prefix of the same fold.

**Corrections need a group, not just a monoid.** FAERS re-issues a case under a higher version, sometimes with different drugs or reactions. `Long` counts have inverses, so `TwoByTwo` is also a commutative group: a revised case is handled by combining the inverse of its old contribution with its new one. The existing test "incremental equals full rebuild, row for row" (phase 4) is the proof that this is done correctly.

Other monoids in the system:

| Value | Combine | Used for |
|---|---|---|
| `StageResult(rowsIn, rowsOut, rowsRejected, newestSourceDate)` | Sum the counts, take the later date | Run totals are `stages.combineAll` |
| `Map[Quarter, TwoByTwo]` | Combine values key by key | Counts by quarter for the drill-down chart |
| `Map[RejectReason, Long]` | Sum per key | Reject summary on the pipeline health page |
| Serious-outcome tally | Sum | The seriousness part of the score |

## 2. Functors and applicatives: no row silently lost

Parsing a row either works or it does not, and the type says so. TableParser returns `Try[A]` per row; we turn that into `Either[Reject, A]` and never throw inside a Spark task.

```scala
def parseRow(q: Quarter, line: String): Either[Reject, FaersDrug] =
  rowParser.parse(header)(line).toEither.left.map(e => Reject(q, line, e.getMessage))
```

`Either` is a functor, so later cleaning steps are `map` calls that cannot touch the failure side. The accounting identity "lines in = rows out + rejects" holds by construction, because every line becomes exactly one `Left` or one `Right`.

Field checks use `ValidatedNel`, the **applicative** that keeps every error instead of stopping at the first:

```scala
def validate(r: RawDemo): ValidatedNel[FieldError, Demo] =
  (caseId(r.caseid), version(r.caseversion), reportDate(r.fda_dt)).mapN(Demo.apply)
```

A row with a bad date and a bad version is rejected once, with both reasons. The reject table then shows what is actually wrong with a source, which the free tools do not report at all.

`Option` is used the same way for values that may be missing (an unresolved drug name has `rxcui: Option[String]`); there are no nulls in case classes.

## 3. Monads: a run that stops at the first failed check

A piece of a run needs the run context, can fail, and produces a result. That is a function `RunContext => Either[StageError, A]`, which is a monad (a reader over `Either`). It is called `Step`; the existing `Stage` trait is unchanged, and `Step.of(stage)` wraps a stage (task F7):

```scala
final case class Step[A](run: RunContext => Either[StageError, A]) {
  def map[B](f: A => B): Step[B] = Step(ctx => run(ctx).map(f))
  def flatMap[B](f: A => Step[B]): Step[B] = Step(ctx => run(ctx).flatMap(a => f(a).run(ctx)))
}

val quarterly: Step[StageResult] = for {
  r1 <- parseFaers
  r2 <- resolveNames
  r3 <- cleanCases
  _  <- qualityChecks        // a failed check is a Left: nothing after it runs
  r4 <- signals
  r5 <- publish
} yield List(r1, r2, r3, r4, r5).combineAll
```

- The for-comprehension shows the shape of a run. The orchestrator (task C1) builds the same composition from the registered stages, in dependency order.
- A failed quality check short-circuits. Publishing bad numbers is not prevented by a flag someone must remember to test; it cannot be reached. A check that only warns (the AI reader's) does not stop the run.
- `Step` gets a lawful `Monad` instance and is checked with the monad laws, so regrouping the steps of a run cannot change its result.

Drug-name resolution is the same shape with `Option`: try the override file, then the active-ingredient column, then the exact match, then the stripped match. That is `orElse` over four functions, and each function is tested alone.

## 4. Semilattices: one answer however the label is read

A drug and reaction can be mentioned many times in a label: once plainly, once negated, in different sections. The final status is the strongest evidence found:

```scala
sealed abstract class Evidence(val rank: Int)
case object NotFound    extends Evidence(0)
case object NegatedOnly extends Evidence(1)
case object Listed      extends Evidence(2)
```

Combining by "higher rank wins" is associative, commutative and **idempotent** (a bounded semilattice). So the decision is the same whichever section is read first, however Spark partitions the sentences, and however many times the same sentence is seen. Re-running extraction can never flip a result. The AI reader's findings are not part of this evidence and never change a status.

## 5. Type classes: one definition per behaviour

| Type class | Instances | What it removes |
|---|---|---|
| TableParser's `CellParser` and row parsers | One per FAERS file type | Hand-written column indexing; header changes across years are handled in one place |
| `Monoid` | Section 1 | Per-table aggregation code |
| `TableCheck[T]` | Built from a table's case class | Copy-pasted key and schema definitions; a table's columns and keys are stated once |
| Spark `Encoder` (typed `Dataset[T]`) | Derived from case classes | Column-name strings; a renamed field is a compile error, not a failed job at 2 a.m. |

Sealed traits model every closed set (change-event kind, triage status, cadence, resolution method), so the compiler reports a missing case when a new kind is added.

## 6. Laws as tests

Every instance above is checked with ScalaCheck and cats-laws, not just with examples:

| Property | Catches |
|---|---|
| Monoid and group laws for `TwoByTwo`, `StageResult` | Any aggregate that would differ between one executor and many |
| `stats(x combine y)` equals `stats` of the whole | An incremental update that drifts from a full rebuild |
| Semilattice laws for `Evidence` | A labeled status that depends on reading order |
| Monad laws for `Step` | A run whose result depends on how stages are grouped |
| PRR is 1 when rates are equal; the interval contains the estimate | Arithmetic mistakes in the statistics |
| Matcher offsets reproduce the passage exactly | Evidence on screen that does not match the label |

## 7. Why this makes the system better, stated carefully

- **Reproducible.** The same inputs give the same flags on a laptop and on a cluster, and the laws are the reason. Public tools publish numbers; they do not publish a proof that an update equals a rebuild.
- **Accountable.** Every input line is a result or a reject with all its reasons, enforced by types.
- **Cheap to keep current.** A new quarter or a corrected case can be applied as a `combine`, and a test proves it equals the full recount.
- **Fast backtest.** History is a prefix of the stored per-quarter counts, so the 40-odd past quarters are not recounted from the cases.

What it does not do: it does not improve the statistics themselves, and it does not fix what voluntary reporting leaves out. Those limits are in [data-issues.md](data-issues.md).

## 8. Where each idea is built

There is no separate phase for this. Each idea is built inside the task that owns the code, in a "Functional design" section of that task's brief. None of them changes an output.

| Idea | Built in | Done when |
|---|---|---|
| `Step` monad, `StageResult` monoid, generic `MonoidAggregator` | F7 | Monad and monoid laws pass; aggregating a Dataset equals combining on the driver |
| The run as a composition of steps | C1 | A stage after a failed stage is never run; run totals are the monoid sum |
| All reasons for a rejected line (`ValidatedNel`) | I2 | A line with two faults gives one reject with two reasons |
| `TwoByTwo` commutative group | G2 | Group laws pass; `fromMarginals` is additive |
| `Evidence` semilattice for labeled status | L5 | Laws pass; shuffled input gives identical results |
| `TableCheck[T]` type class | C5 | A spec built from a case class has its columns and keys |
| Delta update of counts by inverse and combine | C2 (last step, optional) | Incremental with `delta` equals a full rebuild, row for row |
| As-of counts as a prefix of the per-quarter sum | V1 | Prefix counts equal a re-run on filtered data; time per quarter recorded |

Library note: `pipeline` uses `cats-core` 2.8.0 and, for tests, `cats-laws` 2.8.0 and `discipline-scalatest`. Spark's MLlib brings in `cats-kernel` 2.8.0 through Breeze, Spire and Algebra, so the same version is used; F1 confirmed this (`docs/results/F1.md`).
