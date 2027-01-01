# MedSignal in Docker

`docker-compose.yml` in the repository root starts three containers:

| Service | Image | What it does |
|---|---|---|
| `db` | `postgres:17.12-alpine` | The serving database. Its files are in the volume `pgdata` |
| `pipeline` | `medsignal-pipeline` (Spark 4.0.5, Scala 2.13, Java 21) | Runs once under `spark-submit` and exits: loads the formulary, then publishes the result tables into `db` |
| `app` | `medsignal-app` (JRE 21) | The API and the web pages on port 8080. Starts only after `pipeline` has finished without error |

Both MedSignal images are built from `docker/Dockerfile`, which compiles the jars with sbt inside Docker. Only Docker is needed on the machine.

## Start

From the repository root:

```sh
docker compose up --build
```

Then open `http://localhost:8080`, or check it with:

```sh
docker/smoke.sh
```

Data needs a sign-in. Without an account the script checks only the pages and that data is refused. To check the published data too, create the first administrator in the browser and set `MEDSIGNAL_SMOKE_USER` and `MEDSIGNAL_SMOKE_PASSWORD`.

Stop with Ctrl-C or `docker compose down`. `docker compose down -v` also deletes the serving database, triage decisions included.

## The data folder

The pipeline container reads and writes the data folder of the host, mounted as `/data`. It is `./data` unless `MEDSIGNAL_DATA_DIR` names another folder:

```sh
MEDSIGNAL_DATA_DIR=/home/me/code/MedSignal/data docker compose up --build
```

**The folder must already hold the result tables** (`results/Drug`, `results/Signal`, `results/AdverseEventStat`), built by an earlier pipeline run on the host or in the container. The publish stage stops when they are missing, and the application then does not start. There is no sample data set in the repository.

An empty data folder gets the committed reference files (`data/reference`) copied into it, so `raw.formulary` runs anywhere.

The pipeline writes as user 1000, the first user of a Linux or WSL installation. If `id -u` says something else, set `MEDSIGNAL_UID` and `MEDSIGNAL_GID` and build again.

## Settings

Set them in the shell or in a `.env` file in the repository root; `docker/.env.example` lists every one with its default. `.env` is git-ignored: never commit it.

| Variable | Default | Meaning |
|---|---|---|
| `MEDSIGNAL_DATA_DIR` | `./data` | Data folder on the host |
| `MEDSIGNAL_DB_NAME`, `MEDSIGNAL_DB_USER`, `MEDSIGNAL_DB_PASSWORD` | `medsignal` | Serving database. The default password is for a local demo only |
| `MEDSIGNAL_APP_PORT` | `8080` | Port of the application on the host |
| `MEDSIGNAL_PIPELINE_COMMAND` | `stages raw.formulary publish.serving` | What the pipeline container runs |
| `MEDSIGNAL_DRIVER_MEMORY` | `4g` | Heap of the Spark driver |
| `MEDSIGNAL_JAVA_OPTIONS` | empty | More options for the Spark driver, for example `-Dmedsignal.publish.skipUnchanged=false` |
| `MEDSIGNAL_UID`, `MEDSIGNAL_GID` | `1000` | Owner of the files the pipeline writes (used when the image is built) |
| `OPENFDA_API_KEY` | not set | Passed to the pipeline when set on the host |

## Other pipeline runs

The pipeline container takes the same commands as the host:

```sh
# an orchestrated run (medsignal.run.Main); --dry-run only prints the plan
docker compose run --rm pipeline run daily --dry-run
docker compose run --rm pipeline run daily

# named stages, one after another (medsignal.common.StageRunner)
docker compose run --rm pipeline stages results.drug publish.serving

# a shell in the container
docker compose run --rm pipeline bash
```

A run other than the default downloads from the same public sources as on the host and can take hours on the full data. The application keeps serving while a publish runs.

## Look inside the database

```sh
docker compose exec db psql -U medsignal -d medsignal -c '\dt'
```
