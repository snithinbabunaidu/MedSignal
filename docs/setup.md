# Setup

How to take a new machine to a passing `sbt test`, and where data and configuration live.

Supported: Linux, macOS, and Windows through WSL2 or Docker. **Spark does not run properly on native Windows** (it needs `winutils.exe` and still fails on file permissions), so on Windows every command below is run inside WSL2.

## 1. Prerequisites

| Tool | Version | Check |
|---|---|---|
| Git | any recent | `git --version` |
| JDK | 21 (Temurin) | `java -version` shows 21 |
| sbt | 1.x launcher | `sbt --version` |

The build pins sbt 1.13.1 and the Scala versions itself; any 1.x launcher fetches them.

### Windows: WSL2

In PowerShell, once:

```powershell
wsl --install -d Ubuntu
```

Then open Ubuntu and do everything else there.

**Clone inside the Linux file system** (for example `~/code/MedSignal`), not under `/mnt/c`. From Ubuntu, a folder on the Windows drive is several times slower, Delta writes hit permission errors, and a OneDrive folder would try to sync the build output and the data.

### Install JDK 21 and sbt without administrator rights

This is the route that was run on the project's first machine (Ubuntu on WSL2). It needs only `curl`, `tar` and `python3`, which Ubuntu has, and it checks each download against its published checksum.

```sh
mkdir -p ~/tools && cd ~/tools

# JDK 21 (Eclipse Temurin), from the Adoptium API
curl -fsSL "https://api.adoptium.net/v3/assets/latest/21/hotspot?architecture=x64&image_type=jdk&os=linux&vendor=eclipse" -o jdk21.json
read -r JDK_URL JDK_SHA < <(python3 -c 'import json; p = json.load(open("jdk21.json"))[0]["binary"]["package"]; print(p["link"], p["checksum"])')
curl -fsSL "$JDK_URL" -o jdk21.tar.gz
echo "$JDK_SHA  jdk21.tar.gz" | sha256sum -c -
mkdir -p jdk-21 && tar -xzf jdk21.tar.gz -C jdk-21 --strip-components=1

# sbt launcher, from the sbt releases on GitHub
SBT_VER=1.13.1
curl -fsSL "https://github.com/sbt/sbt/releases/download/v$SBT_VER/sbt-$SBT_VER.tgz" -o sbt.tgz
curl -fsSL "https://github.com/sbt/sbt/releases/download/v$SBT_VER/sbt-$SBT_VER.tgz.sha256" -o sbt.tgz.sha256
echo "$(awk '{print $1}' sbt.tgz.sha256)  sbt.tgz" | sha256sum -c -
tar -xzf sbt.tgz
rm -f jdk21.json jdk21.tar.gz sbt.tgz sbt.tgz.sha256

# put both on the path for every new terminal
cat > ~/tools/env.sh <<'EOF'
export JAVA_HOME="$HOME/tools/jdk-21"
export PATH="$JAVA_HOME/bin:$HOME/tools/sbt/bin:$PATH"
EOF
echo '[ -f "$HOME/tools/env.sh" ] && . "$HOME/tools/env.sh"' >> ~/.bashrc
. ~/tools/env.sh
java -version && sbt --version
```

On an ARM machine replace `architecture=x64` with `architecture=aarch64`; on macOS replace `os=linux` with `os=mac`.

**Other routes.** SDKMAN (`https://sdkman.io`) installs both with two commands and is simpler if `zip` and `unzip` are installed (`sudo apt install zip unzip`); choose a Temurin 21 from `sdk list java`. A system package of JDK 21 also works. Neither was run for this guide.

### Alternative: Docker

No JDK or sbt on the host. From the repository root:

```sh
docker run --rm -it \
  -v "$PWD":/work -w /work \
  -v "$HOME/.ivy2":/root/.ivy2 \
  -v "$HOME/.cache/coursier":/root/.cache/coursier \
  sbtscala/scala-sbt:eclipse-temurin-21.0.13.1_2_1.13.1_2.13.18 \
  sbt test
```

The image tag was checked to exist on Docker Hub on 2026-12-03. The command itself was not run for this guide; the WSL2 route above was. Files the container writes (`target/`, `data/`) belong to root on Linux hosts.

## 2. Libraries

Nothing to build first. Every dependency, including the professor's TableParser and XmlDoc, comes from Maven Central (see `docs/results/F1.md`).

## 3. First build

```sh
git clone https://github.com/snithinbabunaidu/MedSignal.git
cd MedSignal
sbt test
```

The first run downloads about 700 MB of libraries and takes several minutes. The suite has grown to about 1,260 tests: a fresh-eyes run took 21 min 35 s on WSL2 while another Spark job shared the machine, and the CI build, which also measures coverage, takes about half an hour. The time on an idle machine is not measured. A pass ends with one `All tests passed.` per module (`pipeline`, `labels`, `app`) and a final `[success]` line. `app` also reports `canceled 1`: the latency test `ApiLatencySpec` runs only when `MEDSIGNAL_PERF_URL` names a running app, and is canceled otherwise. That is a pass.

Spark prints many `INFO` and `WARN` lines while the `pipeline` tests run. These are normal: `WARN NativeCodeLoader`, `WARN Utils: Your hostname ... resolves to a loopback address`, and `WARNING: Using incubator modules`.

## 4. Data directory

Everything the pipeline reads and writes is under one folder, `data/` in the repository root by default.

| Path | Holds | In Git |
|---|---|---|
| `data/reference/` | Small hand-kept files: `formulary.csv`, `fda_warnings.csv`, checked labels | **Yes** |
| `data/raw/<source>/` | Downloaded files (`faers`, `dailymed`, ...) | No |
| `data/raw/<table>`, `data/clean/<table>`, `data/results/<table>` | Delta tables | No |
| `data/ops/<table>` | `run_manifest`, `run_metrics`, `rejects`, `check_result`, `extraction_score`, `ai_section_read`, `ai_score` | No |
| `data/second_reader/` | The AI reader's saved answers and spend ledger | No |
| `data/interchange/labels/` | JSON Lines written by the `labels` module, read by `pipeline` | No |
| `data/serving/` | The database the web application reads | No |

`.gitignore` ignores all of `data/` except `data/reference/`, so downloaded and derived data cannot be committed by accident. Deleting `data/` except `data/reference/` resets the pipeline; the tables can be rebuilt. Two things cannot: `data/second_reader/` holds paid answers and the spend ledger that enforces the budget, and `data/serving/` holds what people recorded in the app. Keep both.

Disk: all FAERS quarters since 2014Q3 are an estimated 2 GB zipped and 12 GB unpacked (from the two quarters measured in F4). The Delta tables built from them come on top; allow a few times that.

## 5. Configuration

Paths and connection settings are in `pipeline/src/main/resources/application.conf`. Thresholds are not: each task keeps its own in `pipeline/src/main/resources/conf.d/<task id>.conf`.

Three ways to change a value, without editing a committed file:

| How | Example |
|---|---|
| Environment variable, for the keys that have one | `export MEDSIGNAL_DATA_DIR=/big/disk/medsignal` |
| System property, for any key | `JAVA_TOOL_OPTIONS=-Dmedsignal.dataDir=/big/disk/medsignal sbt "pipeline/runMain ..."`; `sbt -D...` does not reach the run, which has its own process |
| A private file | `JAVA_TOOL_OPTIONS=-Dconfig.file=/home/me/medsignal-local.conf sbt ...`; the file starts with `include classpath("application.conf")` and then sets its own values |

Environment variables read by the configuration:

| Variable | Sets | Needed |
|---|---|---|
| `MEDSIGNAL_DATA_DIR` | `medsignal.dataDir` | Only to move the data folder |
| `MEDSIGNAL_SERVING_PASSWORD` | `medsignal.serving.password` | Only with PostgreSQL; the default H2 file database has none |
| `OPENFDA_API_KEY` | `medsignal.openfda.apiKey` | Optional; raises openFDA's daily request limit |
| `MEDSIGNAL_SECONDREADER_ENABLED` | `medsignal.secondreader.enabled` | Only to let the AI reader send paid requests; `false` by default |
| `MEDSIGNAL_SECONDREADER_DIR` | `medsignal.secondreader.dir` | Only to move the AI reader's answers and ledger from `<data folder>/second_reader` |
| `ANTHROPIC_API_KEY` | read by the Anthropic SDK | Only with paid requests turned on |
| `MEDSIGNAL_SERVING_URL`, `MEDSIGNAL_SERVING_USER` | the app's serving database | Only to move the serving database. The pipeline does not read them: see [the runbook](runbook.md#publishing-from-another-folder) |
| `MEDSIGNAL_APP_PORT` | the app's port | Only if 8080 is taken |
| `MEDSIGNAL_PERF_URL` | the URL `ApiLatencySpec` measures, for example `http://localhost:8080` | Only to measure latency; without it that one test is canceled |

**Never commit a password or an API key.** Keep them in environment variables or in a private file outside the repository.

## 6. Running things

`sbt run` and `sbt runMain` start in the repository root for every module, so `data/` is always `<root>/data`.

```sh
# one stage
sbt "pipeline/runMain medsignal.common.StageRunner raw.formulary"

# with options
sbt "pipeline/runMain medsignal.common.StageRunner <stage name> --cadence full --as-of 2024Q3"
```

- **What to look for.** Through `sbt runMain`, Spark's log goes to standard error, so sbt tags every Spark line `[error]`, `INFO` lines included. That is not a failure. The result is one line near the end, `<stage>: StageResult(<in>,<out>,<rejected>,...)`, for example `raw.formulary: StageResult(152,152,0,None)`, followed by `[success]`. A failure has no `StageResult` line; it ends with a stack trace and sbt's own `[error]` line about a non-zero exit code.
- **Memory.** Tests and runs of `pipeline` get a 4 GB heap (`-Xmx4g` in `build.sbt`). The project's machines have 16 GB, with 15 GB given to WSL2; smaller machines were not tried. `sbt test` was killed by the Linux out-of-memory killer once, while another Spark job ran on the same machine, so run one Spark job at a time. On WSL2 the virtual machine gets half of the computer's memory by default; to change it, set `memory=` under `[wsl2]` in `%UserProfile%\.wslconfig` on Windows and run `wsl --shutdown`.
- **Spark UI.** While a job runs: `http://localhost:4040`. Tests switch the UI off.
- **Always run Spark code through sbt.** sbt passes the JVM options Spark needs on JDK 21.

## 7. IDE

IntelliJ IDEA with the Scala plugin, or VS Code with Metals. Import the sbt build as it is: `pipeline` is Scala 2.13, `labels` and `app` are Scala 3, and both tools handle that from `build.sbt`.

On Windows, open the project **from WSL** so the IDE uses the Linux JDK and file system: in IntelliJ, File > Open and pick the folder under `\\wsl.localhost\Ubuntu\...`; in VS Code, run `code .` from the Ubuntu terminal with the WSL extension installed. Set the project JDK to the JDK 21 inside WSL.

## 8. Troubleshooting

| Symptom | Cause and fix |
|---|---|
| `HADOOP_HOME and hadoop.home.dir are unset`, or a `winutils` error | You are on native Windows. Use WSL2 (section 1) |
| `InaccessibleObjectException`, `module java.base does not "opens ..."` | Spark was started without its JVM options. Run through sbt, not directly from the IDE or with plain `java` |
| `java.lang.OutOfMemoryError` | Lower `medsignal.spark.shufflePartitions`, or give WSL2 more memory (section 6) |
| `Service 'SparkUI' could not bind on port 4040` | Another Spark job is running. Harmless: Spark takes 4041, 4042, ... |
| `sbt: command not found` in a new terminal | `~/tools/env.sh` is not loaded: run `. ~/tools/env.sh` and check the line in `~/.bashrc` |
| `Path does not exist: .../pipeline/data/...` | An old checkout: `sbt run` used to start in the module folder. Pull the latest `build.sbt` |
| Tests fail only on `/mnt/c/...` | The clone is on the Windows drive. Move it into the Linux file system |
| `unclosed comment` at a Scaladoc that looks fine | The comment contains a slash followed by a star (for example in a file pattern). Scala comments nest; reword it |

## 9. Before you commit

Formatting, the commit message format and the pull request rules are in [CONTRIBUTING.md](../CONTRIBUTING.md) and [branching.md](branching.md). Format with `sbt scalafmtAll scalafmtSbt`; CI rejects unformatted code.
