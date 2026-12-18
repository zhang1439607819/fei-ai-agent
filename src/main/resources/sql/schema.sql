-- Enterprise AI Agent Platform Schema (PostgreSQL 16 + pgvector)
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS hstore;
CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

-- 1. Multi-turn Agent Sessions with rolling summary compaction
CREATE TABLE IF NOT EXISTS agent_session (
    session_id            VARCHAR(64) PRIMARY KEY,
    title                 VARCHAR(255) NOT NULL DEFAULT '新会话',
    rolling_summary       TEXT NOT NULL DEFAULT '',
    summary_message_count INTEGER NOT NULL DEFAULT 0,
    total_tokens          BIGINT NOT NULL DEFAULT 0,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 2. Ordered Conversation Messages
CREATE TABLE IF NOT EXISTS agent_message (
    id               BIGSERIAL PRIMARY KEY,
    session_id       VARCHAR(64) NOT NULL REFERENCES agent_session(session_id) ON DELETE CASCADE,
    run_id           VARCHAR(64),
    role             VARCHAR(32) NOT NULL,
    content          TEXT NOT NULL,
    estimated_tokens INTEGER NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_agent_message_session_id ON agent_message(session_id, id);

-- 3. Execution Run Audit (plan, step count, latency, token savings, cancellation status)
CREATE TABLE IF NOT EXISTS agent_run (
    run_id             VARCHAR(64) PRIMARY KEY,
    session_id         VARCHAR(64) NOT NULL REFERENCES agent_session(session_id) ON DELETE CASCADE,
    user_prompt        TEXT NOT NULL,
    status             VARCHAR(32) NOT NULL,
    plan_json          TEXT,
    step_count         INTEGER NOT NULL DEFAULT 0,
    tool_call_count    INTEGER NOT NULL DEFAULT 0,
    saved_tokens       INTEGER NOT NULL DEFAULT 0,
    latency_ms         BIGINT NOT NULL DEFAULT 0,
    error_message      TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    finished_at        TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_agent_run_session_created ON agent_run(session_id, created_at DESC);

-- 4. Knowledge Base Documents (with SHA-256 content_hash deduplication)
CREATE TABLE IF NOT EXISTS kb_document (
    doc_id       VARCHAR(64) PRIMARY KEY,
    title        VARCHAR(255) NOT NULL,
    category     VARCHAR(64) NOT NULL DEFAULT 'general',
    source       VARCHAR(255) NOT NULL DEFAULT 'upload',
    content_hash VARCHAR(64) NOT NULL UNIQUE,
    chunk_count  INTEGER NOT NULL DEFAULT 0,
    char_count   INTEGER NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_kb_document_category ON kb_document(category);

-- 5. Knowledge Base Chunks (paired with pgvector embeddings & BM25 inverted index)
CREATE TABLE IF NOT EXISTS kb_chunk (
    chunk_id      VARCHAR(64) PRIMARY KEY,
    doc_id        VARCHAR(64) NOT NULL REFERENCES kb_document(doc_id) ON DELETE CASCADE,
    chunk_index   INTEGER NOT NULL,
    section_title VARCHAR(255) NOT NULL DEFAULT '',
    content       TEXT NOT NULL,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_kb_chunk_doc_id ON kb_chunk(doc_id, chunk_index);
