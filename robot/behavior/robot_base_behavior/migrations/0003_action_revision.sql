ALTER TABLE actions ADD COLUMN revision INTEGER NOT NULL DEFAULT 1 CHECK (revision >= 1);

INSERT INTO meta (key, value) VALUES ('actions_revision', '1');
