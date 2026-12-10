-- The serving table V8's publisher creates, and rows for four of the five seeded signals (A2/seed.sql).
CREATE TABLE IF NOT EXISTS signal_exposure (
  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, data_year INT NOT NULL,
  reports_per_100k_claims DOUBLE PRECISION,
  PRIMARY KEY (rxcui, term));

INSERT INTO signal_exposure VALUES ('6809', 'LACTIC ACIDOSIS', 2024, 1.2);
INSERT INTO signal_exposure VALUES ('1373458', 'FOURNIER''S GANGRENE', 2023, 13.5);
INSERT INTO signal_exposure VALUES ('1373458', 'KETOACIDOSIS', 2024, 22.5);
-- empagliflozin had fewer Part D claims than the minimum: a row with no rate
INSERT INTO signal_exposure VALUES ('1488564', 'KETOACIDOSIS', 2024, NULL);
