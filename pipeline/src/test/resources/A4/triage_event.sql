CREATE TABLE IF NOT EXISTS triage_event (
  event_id VARCHAR PRIMARY KEY, rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL,
  decision VARCHAR NOT NULL, note VARCHAR, user_name VARCHAR NOT NULL, decided_at TIMESTAMP NOT NULL);

INSERT INTO triage_event VALUES ('e1', '1', 'X', 'review', 'look at the label', 'nb', TIMESTAMP '2026-12-08 09:00:00');
INSERT INTO triage_event VALUES ('e2', '1', 'X', 'dismiss', 'known effect', 'nb', TIMESTAMP '2026-12-08 10:00:00');
INSERT INTO triage_event VALUES ('e3', '2', 'Y', 'escalate', NULL, 'zb', TIMESTAMP '2026-12-08 09:30:00');
INSERT INTO triage_event VALUES ('e4', '2', 'Y', 'maybe', NULL, 'zb', TIMESTAMP '2026-12-08 11:00:00');
