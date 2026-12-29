CREATE TABLE clients (
  id TEXT PRIMARY KEY,
  device_name TEXT NOT NULL,
  token_sha256 BLOB NOT NULL UNIQUE CHECK (length(token_sha256) = 32),
  created_at INTEGER NOT NULL
);
