-- Agentica database schema (SQLite)
--
-- Authoritative DDL dumped from a freshly initialised agentica.db.
-- All tables are created lazily by the stores at startup with
-- CREATE TABLE IF NOT EXISTS; existing databases are migrated in place
-- by additive ALTER TABLE statements, so a fresh install and a migrated
-- one converge on the schema below.
--
-- Text timestamps are ISO-8601 instant strings; TEXT id columns are UUIDs.
-- JSON-valued columns (attachments, tool_calls, steps, metadata, input,
-- output) serialise with the exact camelCase field names of the
-- corresponding Scala models.


-- ---------------------------------------------------------------------------
-- Domain tables (agentica.dal / ScalaSQL-mapped)
-- ---------------------------------------------------------------------------

-- One chat session per row. last_response_id threads the OpenAI Responses
-- API conversation chain; it is cleared when the server reports the chain
-- no longer exists.
CREATE TABLE sessions (
    id               TEXT PRIMARY KEY,
    title            TEXT NOT NULL,
    created_at       TEXT NOT NULL,
    updated_at       TEXT NOT NULL,
    model            TEXT NOT NULL,
    root_path        TEXT,
    last_response_id TEXT,
    workspace_kind   TEXT NOT NULL DEFAULT 'user'
);

-- Conversation messages. attachments and tool_calls are JSON arrays;
-- tool_call_id links a tool-result message back to the invoking call.
CREATE TABLE messages (
    id            TEXT PRIMARY KEY,
    session_id    TEXT NOT NULL,
    role          TEXT NOT NULL,
    content       TEXT NOT NULL,
    timestamp     TEXT NOT NULL,
    attachments   TEXT NOT NULL DEFAULT '[]',
    tool_call_id  TEXT,
    tool_calls    TEXT,
    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
);

-- One row per tool execution inside a run. input/output are JSON objects.
CREATE TABLE tool_runs (
    id          TEXT PRIMARY KEY,
    session_id  TEXT NOT NULL,
    tool        TEXT NOT NULL,
    input       TEXT NOT NULL DEFAULT '{}',
    output      TEXT NOT NULL DEFAULT '{}',
    status      TEXT NOT NULL,
    trace_id    TEXT NOT NULL,
    duration_ms INTEGER NOT NULL DEFAULT 0,
    iteration   INTEGER NOT NULL DEFAULT 0,
    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
);

-- Per-LLM-call token accounting, keyed by trace for correlation with
-- tool_runs and agent_turns sharing the same trace_id.
CREATE TABLE token_usage (
    id                TEXT PRIMARY KEY,
    trace_id          TEXT NOT NULL,
    session_id        TEXT NOT NULL,
    model             TEXT NOT NULL,
    prompt_tokens     INTEGER,
    completion_tokens INTEGER,
    latency_ms        INTEGER NOT NULL DEFAULT 0,
    created_at        TEXT NOT NULL,
    kind              TEXT NOT NULL DEFAULT 'chat',
    tool              TEXT NOT NULL DEFAULT '',
    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
);

-- A persisted agent turn: the user/assistant message pair plus the JSON
-- array of intermediate steps (tool calls, reasoning, citations).
CREATE TABLE agent_turns (
    id                TEXT PRIMARY KEY,
    session_id        TEXT NOT NULL,
    user_msg_id       TEXT NOT NULL,
    assistant_msg_id  TEXT NOT NULL,
    steps             TEXT NOT NULL DEFAULT '[]',
    trace_id          TEXT NOT NULL,
    timestamp         TEXT NOT NULL,
    metadata          TEXT NOT NULL DEFAULT '{}',
    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
);

-- Session-scoped key/value memory written by the memory tools.
CREATE TABLE memory_entries (
    session_id  TEXT NOT NULL,
    key         TEXT NOT NULL,
    value       TEXT NOT NULL,
    updated_at  TEXT NOT NULL,
    PRIMARY KEY (session_id, key),
    FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
);

-- Permission grants for tool execution. session_id NULL means the grant
-- applies to all sessions; ttl is one of once/session/always.
CREATE TABLE permission_grants (
    id          TEXT PRIMARY KEY,
    session_id  TEXT,
    tool_set    TEXT NOT NULL,
    path_prefix TEXT,
    ttl         TEXT NOT NULL,
    created_at  TEXT NOT NULL
);


-- ---------------------------------------------------------------------------
-- Full-text search index (agentica.search.SearchIndexImpl)
-- ---------------------------------------------------------------------------

-- File-chunk metadata backing the FTS index. replaced_by chains a stale
-- indexing generation to the one that superseded it.
CREATE TABLE chunk_meta (
    kind          TEXT NOT NULL,
    root_id       TEXT NOT NULL DEFAULT '',
    session_id    TEXT NOT NULL DEFAULT '',
    run_id        TEXT NOT NULL DEFAULT '',
    source_path   TEXT NOT NULL,
    last_modified INTEGER NOT NULL,
    size_bytes    INTEGER NOT NULL,
    line_count    INTEGER NOT NULL,
    chunk_count   INTEGER NOT NULL,
    indexed_at    INTEGER NOT NULL,
    replaced_by   TEXT,
    PRIMARY KEY (kind, root_id, session_id, run_id, source_path)
);

CREATE INDEX chunk_meta_indexed ON chunk_meta (kind, indexed_at);

CREATE INDEX chunk_meta_session ON chunk_meta (session_id);

-- FTS5 full-text index over chunk content. UNINDEXED columns are stored
-- but not tokenised; retrieval uses bm25() ranking.
CREATE VIRTUAL TABLE chunk_fts USING fts5(
    text,
    kind        UNINDEXED,
    root_id     UNINDEXED,
    session_id  UNINDEXED,
    run_id      UNINDEXED,
    source_path UNINDEXED,
    chunk_index UNINDEXED,
    start_line  UNINDEXED,
    end_line    UNINDEXED,
    tokenize = 'unicode61 remove_diacritics 2'
);

-- The FTS5 module automatically maintains these shadow tables for
-- chunk_fts; they are never written directly:
--   chunk_fts_config   (k PRIMARY KEY, v) WITHOUT ROWID
--   chunk_fts_content  (id INTEGER PRIMARY KEY, c0..c8)
--   chunk_fts_data     (id INTEGER PRIMARY KEY, block BLOB)
--   chunk_fts_docsize  (id INTEGER PRIMARY KEY, sz BLOB)
--   chunk_fts_idx      (segid, term, pgno, PRIMARY KEY(segid, term)) WITHOUT ROWID
