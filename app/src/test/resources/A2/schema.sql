CREATE TABLE IF NOT EXISTS drug (
  rxcui VARCHAR PRIMARY KEY, name VARCHAR NOT NULL, drug_class VARCHAR, on_formulary BOOLEAN NOT NULL);

CREATE TABLE IF NOT EXISTS signal (
  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL,
  a BIGINT NOT NULL, b BIGINT NOT NULL, c BIGINT NOT NULL, d BIGINT NOT NULL,
  prr DOUBLE PRECISION, chi_square DOUBLE PRECISION, ror DOUBLE PRECISION,
  ror_lower DOUBLE PRECISION, ror_upper DOUBLE PRECISION,
  serious_share DOUBLE PRECISION, growth4q DOUBLE PRECISION, score DOUBLE PRECISION,
  first_flagged_quarter VARCHAR, indication_flag BOOLEAN NOT NULL, spike_flag BOOLEAN NOT NULL,
  labeled_status VARCHAR NOT NULL, deciding_set_id VARCHAR, deciding_version INT,
  passage VARCHAR, sections_searched VARCHAR NOT NULL, triage_status VARCHAR NOT NULL,
  PRIMARY KEY (rxcui, term));

CREATE TABLE IF NOT EXISTS adverse_event_stat (
  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, quarter VARCHAR NOT NULL,
  cases BIGINT NOT NULL, serious_cases BIGINT NOT NULL, death_cases BIGINT NOT NULL,
  cumulative_cases BIGINT NOT NULL, PRIMARY KEY (rxcui, term, quarter));

CREATE TABLE IF NOT EXISTS labeled_reaction (
  rxcui VARCHAR NOT NULL, set_id VARCHAR NOT NULL, version INT NOT NULL, term VARCHAR NOT NULL,
  extractor_version VARCHAR NOT NULL, loinc VARCHAR NOT NULL, passage VARCHAR NOT NULL,
  start_offset INT NOT NULL, end_offset INT NOT NULL, negated BOOLEAN NOT NULL,
  PRIMARY KEY (set_id, version, term, extractor_version));

CREATE TABLE IF NOT EXISTS recall (
  recall_number VARCHAR PRIMARY KEY, rxcui VARCHAR, classification VARCHAR NOT NULL,
  status VARCHAR NOT NULL, reason VARCHAR, product_text VARCHAR, firm VARCHAR,
  initiation_date DATE, report_date DATE NOT NULL, termination_date DATE,
  source_url VARCHAR, on_formulary BOOLEAN NOT NULL);

CREATE TABLE IF NOT EXISTS change_event (
  run_date DATE NOT NULL, kind VARCHAR NOT NULL, object_key VARCHAR NOT NULL,
  rxcui VARCHAR, before_value VARCHAR, after_value VARCHAR,
  PRIMARY KEY (run_date, kind, object_key));

CREATE TABLE IF NOT EXISTS run_metrics (
  run_id VARCHAR, stage VARCHAR NOT NULL, rows_in BIGINT, rows_out BIGINT, rows_rejected BIGINT,
  duration_ms BIGINT, newest_source_date VARCHAR, recorded_at TIMESTAMP);

CREATE TABLE IF NOT EXISTS extraction_score (
  extractor_version VARCHAR NOT NULL, precision_score DOUBLE PRECISION,
  recall_score DOUBLE PRECISION, negation_accuracy DOUBLE PRECISION, scored_at TIMESTAMP);

CREATE INDEX IF NOT EXISTS labeled_reaction_rxcui ON labeled_reaction(rxcui);
CREATE INDEX IF NOT EXISTS change_event_run_date ON change_event(run_date);
CREATE INDEX IF NOT EXISTS recall_status ON recall(status);

CREATE TABLE IF NOT EXISTS triage_event (
  event_id VARCHAR PRIMARY KEY, rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL,
  decision VARCHAR NOT NULL, note VARCHAR, user_name VARCHAR NOT NULL, decided_at TIMESTAMP NOT NULL, reason VARCHAR, cases BIGINT);

CREATE TABLE IF NOT EXISTS term_category (term VARCHAR PRIMARY KEY, category VARCHAR NOT NULL);

CREATE TABLE IF NOT EXISTS set_aside (
  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, cases BIGINT NOT NULL, PRIMARY KEY (rxcui, term));

CREATE TABLE IF NOT EXISTS set_aside_total (reason VARCHAR PRIMARY KEY, cases BIGINT NOT NULL);

CREATE TABLE IF NOT EXISTS pair_flag (
  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, single_sender VARCHAR, copy_share DOUBLE PRECISION,
  PRIMARY KEY (rxcui, term));

CREATE TABLE IF NOT EXISTS term_group (term VARCHAR PRIMARY KEY, members VARCHAR NOT NULL);

CREATE TABLE IF NOT EXISTS signal_priority (
  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, tier INT NOT NULL, queued BOOLEAN NOT NULL,
  PRIMARY KEY (rxcui, term));
