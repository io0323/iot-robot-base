CREATE TABLE actions (
  id TEXT PRIMARY KEY,
  name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 20),
  definition TEXT NOT NULL CHECK (json_valid(definition)),
  builtin INTEGER NOT NULL DEFAULT 0 CHECK (builtin IN (0, 1)),
  updated_at INTEGER NOT NULL
);

CREATE TABLE waypoints (
  id TEXT PRIMARY KEY,
  name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 20),
  marker_id INTEGER NOT NULL UNIQUE CHECK (marker_id BETWEEN 0 AND 49),
  is_home INTEGER NOT NULL DEFAULT 0 CHECK (is_home IN (0, 1)),
  position INTEGER NOT NULL CHECK (position BETWEEN 0 AND 8),
  temp_min REAL, temp_max REAL, humid_min REAL, humid_max REAL,
  warn_action_id TEXT NOT NULL DEFAULT 'warn' REFERENCES actions(id),
  CHECK ((is_home = 1) = (position = 0))
);

CREATE UNIQUE INDEX ux_waypoints_position ON waypoints(position);

CREATE TABLE patrol_runs (
  id TEXT PRIMARY KEY,
  started_at INTEGER NOT NULL,
  ended_at INTEGER,
  duration_ms INTEGER,
  result TEXT CHECK (result IN
    ('completed', 'return_failed', 'cancelled', 'safety_stop', 'power_loss')),
  early_return INTEGER NOT NULL DEFAULT 0 CHECK (early_return IN (0, 1)),
  clock_synced INTEGER NOT NULL CHECK (clock_synced IN (0, 1))
);

CREATE INDEX ix_runs_started ON patrol_runs(started_at DESC);

CREATE TABLE photos (
  id TEXT PRIMARY KEY,
  file_name TEXT NOT NULL UNIQUE,
  bytes INTEGER NOT NULL,
  taken_at INTEGER NOT NULL
);

CREATE TABLE visits (
  id TEXT PRIMARY KEY,
  run_id TEXT NOT NULL REFERENCES patrol_runs(id) ON DELETE CASCADE,
  seq INTEGER NOT NULL,
  waypoint_name TEXT NOT NULL,
  marker_id INTEGER NOT NULL,
  result TEXT NOT NULL CHECK (result IN ('reached', 'unreached')),
  reason TEXT CHECK (reason IN ('not_found', 'blocked', 'lost', 'low_battery')),
  temp_c REAL, humid_pct REAL,
  abnormal INTEGER NOT NULL DEFAULT 0 CHECK (abnormal IN (0, 1)),
  photo_id TEXT REFERENCES photos(id) ON DELETE SET NULL,
  visited_at INTEGER NOT NULL,
  UNIQUE (run_id, seq),
  CHECK ((result = 'unreached') = (reason IS NOT NULL))
);

CREATE TABLE events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  at INTEGER NOT NULL,
  kind TEXT NOT NULL,
  code TEXT,
  detail TEXT
);

CREATE INDEX ix_events_at ON events(at);

CREATE TABLE meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
