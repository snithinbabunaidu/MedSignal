-- The serving table V7's publisher creates.
CREATE TABLE IF NOT EXISTS trial_evidence (
  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, trials BIGINT NOT NULL, affected BIGINT NOT NULL,
  at_risk BIGINT NOT NULL, serious_trials BIGINT NOT NULL, example_nct_id VARCHAR NOT NULL,
  PRIMARY KEY (rxcui, term));
