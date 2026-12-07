-- 3 drugs in 2 classes
INSERT INTO drug VALUES ('6809', 'metformin', 'Hospital common', TRUE);
INSERT INTO drug VALUES ('1373458', 'canagliflozin', 'SGLT2 inhibitor', TRUE);
INSERT INTO drug VALUES ('1488564', 'empagliflozin', 'SGLT2 inhibitor', TRUE);

-- 5 signals: 3 unlabeled, 1 labeled, 1 negated_only, distinct scores
INSERT INTO signal VALUES ('6809', 'LACTIC ACIDOSIS', 40, 960, 200, 98800, 19.6, 600.1, 20.5, 14.5, 29.0,
  0.9, 0.1, 5.5, '2015Q1', FALSE, FALSE, 'labeled', 'set-met', 12, 'Lactic acidosis has resulted in death.',
  '34066-1,34084-4', 'open');
INSERT INTO signal VALUES ('6809', 'PANCREATITIS', 12, 988, 300, 98700, 3.9, 25.2, 4.0, 2.2, 7.1,
  0.6, 0.0, 1.5, '2016Q3', FALSE, FALSE, 'negated_only', 'set-met', 12, 'No cases of pancreatitis were observed.',
  '34066-1,34084-4', 'open');
INSERT INTO signal VALUES ('1373458', 'FOURNIER''S GANGRENE', 30, 470, 20, 99480, 299.0, 8000.0, 317.0, 180.0, 560.0,
  1.0, 0.5, 4.5, '2018Q4', FALSE, TRUE, 'unlabeled', 'set-can', 7, NULL, '34066-1,43685-7,34084-4', 'open');
INSERT INTO signal VALUES ('1373458', 'KETOACIDOSIS', 50, 450, 400, 99100, 24.5, 1100.0, 27.5, 20.0, 37.0,
  0.95, 0.2, 3.5, '2015Q2', FALSE, FALSE, 'unlabeled', 'set-can', 7, NULL, '43685-7,34084-4', 'open');
INSERT INTO signal VALUES ('1488564', 'KETOACIDOSIS', 25, 475, 425, 99075, 11.9, 260.0, 12.3, 8.0, 18.9,
  0.9, -0.1, 2.5, '2016Q1', FALSE, FALSE, 'unlabeled', 'set-emp', 3, NULL, '34084-4', 'open');

-- stats for 2 quarters
INSERT INTO adverse_event_stat VALUES ('6809', 'LACTIC ACIDOSIS', '2024Q1', 10, 9, 2, 30);
INSERT INTO adverse_event_stat VALUES ('6809', 'LACTIC ACIDOSIS', '2024Q2', 10, 8, 1, 40);

-- 2 labeled reactions
INSERT INTO labeled_reaction VALUES ('6809', 'set-met', 12, 'LACTIC ACIDOSIS', 's1.d1.m1.n1', '34066-1',
  'Lactic acidosis has resulted in death.', 0, 38, FALSE);
INSERT INTO labeled_reaction VALUES ('6809', 'set-met', 12, 'PANCREATITIS', 's1.d1.m1.n1', '34084-4',
  'No cases of pancreatitis were observed.', 120, 159, TRUE);

-- 3 recalls of formulary drugs (2 open, 1 terminated, one Class I) and 1 unresolved
INSERT INTO recall VALUES ('D-0001-2024', '6809', 'Class I', 'Ongoing', 'NDMA above limit', 'Metformin ER 500 mg',
  'Firm A', DATE '2024-05-01', DATE '2024-05-10', NULL, 'https://example.test/D-0001-2024', TRUE);
INSERT INTO recall VALUES ('D-0002-2024', '1373458', 'Class II', 'Ongoing', 'Dissolution', 'Canagliflozin 100 mg',
  'Firm B', DATE '2024-06-01', DATE '2024-06-12', NULL, 'https://example.test/D-0002-2024', TRUE);
INSERT INTO recall VALUES ('D-0003-2023', '6809', 'Class II', 'Terminated', 'Labeling', 'Metformin 1000 mg',
  'Firm C', DATE '2023-01-01', DATE '2023-01-11', DATE '2023-12-01', 'https://example.test/D-0003-2023', TRUE);
INSERT INTO recall VALUES ('D-0004-2024', NULL, 'Class III', 'Ongoing', 'Labeling', 'Unknown tablets',
  'Firm D', NULL, DATE '2024-07-01', NULL, 'https://example.test/D-0004-2024', FALSE);

-- change events on two run dates
INSERT INTO change_event VALUES (DATE '2026-12-06', 'recall_opened', 'D-0001-2024', '6809', NULL, 'Ongoing');
INSERT INTO change_event VALUES (DATE '2026-12-07', 'label_updated', 'set-can', '1373458', '6', '7');
INSERT INTO change_event VALUES (DATE '2026-12-07', 'new_signal', '1373458|KETOACIDOSIS', '1373458', NULL, '3.500');

-- 2 run-metric rows for one stage
INSERT INTO run_metrics VALUES ('run-1', 'signals.signal', 100, 90, 0, 1000, '2024Q2', TIMESTAMP '2026-12-06 06:00:00');
INSERT INTO run_metrics VALUES ('run-2', 'signals.signal', 110, 95, 1, 1200, '2024Q3', TIMESTAMP '2026-12-07 06:00:00');

INSERT INTO extraction_score VALUES ('s1.d1.m1.n1', 0.85, 0.80, 0.92, TIMESTAMP '2026-12-07 06:30:00');
