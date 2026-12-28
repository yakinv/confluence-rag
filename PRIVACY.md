# Privacy Policy

This policy describes how the **confluence-rag** project handles data. It is written to reflect the behavior of the code as shipped, not aspirational guarantees. Where a capability is not implemented, this policy does not claim it.

## 1. Overview

`confluence-rag` is a local Java application that builds a **local index** of a **user's own** Confluence Data Center 8.2.3 documentation space and provides full-text (SQLite FTS5), vector (sqlite-vec), and hybrid (RRF) search over that index. It exposes the search to AI agents through a local Model Context Protocol (MCP) server over STDIO.

Confluence remains the single source of truth: the local index is a derived representation and never replaces the original pages.

This policy covers:

- the data the application reads from Confluence;
- the data the MCP server receives from the MCP client;
- what the application stores locally;
- what the application prints to stdout/stderr, and where;
- the absence of telemetry and third-party data transmission.

This policy does **not** cover:

- how the MCP client itself (VeAI, Cursor, or any other AI provider) processes, stores, or transmits data. That is governed by the privacy policy of the respective provider, not by this project.
- the behavior of the user's Confluence instance, which is governed by the user's own Confluence configuration, licensing, and organizational policies.

## 2. Architecture and transport

- The application runs as a **local process** on the machine of the person who starts it. It is a CLI with separate commands: `sync`, `search`, `vector-search`, `hybrid-search`, and `mcp`.
- The MCP server communicates with its MCP host through **STDIO** (standard input and standard output) using the MCP JSON-RPC protocol. It does not open a network port or expose an HTTP endpoint.
- The only outbound network connection the application makes is to the Confluence instance configured by the user, and only during `sync` (see Section 4). The search commands and the MCP server work entirely on local data and do not require a Confluence connection.

## 3. Data processed

**During `sync`** the application reads from Confluence:

- the list of current pages of the configured documentation space (or of the configured root pages and their descendants);
- for each page: its ID, title, space key, version number, web URL, and the page body in Confluence Storage Format (XHTML).

The page content is processed locally to parse it into blocks, split it into chunks, and (when the local embedding model is available) compute embedding vectors. The results are stored in the local index (see Section 5).

**During search** (`search`, `vector-search`, `hybrid-search`, and the MCP tool `search_documentation`) the application receives:

- a search query text;
- a result limit (default 10, maximum 20).

The query is processed only to search the local index. It is not sent to Confluence, not stored in the index, and not transmitted anywhere.

Depending on the requested operation, the application returns matching chunks with page metadata (title, URL, page ID, version, heading path) and a relevance score to stdout or to the MCP client.

## 4. Confluence access

- The application authenticates to Confluence using the **user's** Personal Access Token (PAT), supplied via the `CONFLUENCE_TOKEN` environment variable.
- The token is read from the environment at startup, held **in memory** for the lifetime of the process, and sent as an `Authorization: Bearer …` header on each Confluence REST request.
- The application does not persist or log the token. It checks the origin of pagination links before sending the next request. HTTP diagnostics use fixed route templates and omit the host, full URI, query parameters, pagination link values, headers, request and response bodies, and underlying exception messages.
- The application issues **read-only** Confluence REST calls only: listing pages (`GET /rest/api/content`, `GET /rest/api/content/{id}/child/page`) and reading page content (`GET /rest/api/content/{id}`). It never creates, updates, or deletes Confluence content.
- The index is limited to `CONFLUENCE_DOCUMENTATION_SPACE_KEY` and any configured roots. A root lookup or a page fetch after a move can return content from a different space. The application checks the space before processing that content. An unexpected root or list entry stops synchronization before index changes. A move confirmed when fetching a listed page schedules removal of its old local data.

## 5. Local storage

The application writes to local disk in the following places:

- **The index database** — a SQLite file at `CONFLUENCE_RAG_DB_PATH` (default `data/index.db`). It contains: page metadata (ID, space key, title, URL, version, indexed-at timestamp), text chunks (ordinal, heading path, text, token count), the FTS5 full-text index over the chunks, and (when vectors are enabled) embedding vectors in the `vec_chunks` table.
- **Local model files** — the ONNX embedding model and tokenizer under `CONFLUENCE_RAG_MODEL_DIR` (default `models/multilingual-e5-small-int8`) and the sqlite-vec DLL (default `models/sqlite-vec/vec0.dll`). These are downloaded or copied locally by the user and are excluded from Git.

There is no other local persistence: no cache, no session store, and no temporary files. The token and all in-memory state are discarded when the process exits.

The location, contents, and lifetime of the index database and the model files are under the control of the person who runs the application.

## 6. Logging and telemetry

**Logging.** The application has no logging framework and writes **no log files to disk**. Diagnostic output goes to **stdout** (results and reports) and **stderr** (warnings, errors, and MCP diagnostics — required because stdout is reserved for the MCP JSON-RPC transport). Logged information includes:

- for `sync`, a summary of added, updated, unchanged, removed and failed pages. HTTP failures include the method, a route template, an error category and the status when available. Page-level warnings may include the numeric page ID.
- for the search commands: the matching results (title, URL, page ID, version, heading path, score, chunk text) or an error message;
- for the MCP server: startup mode (hybrid or full-text), a warning when the embedding model is missing or fails to load, and, on a failed tool call, the error message. Initialization failures are printed as a compact exception type and root cause; full stack traces are not written to stderr.

**Developer diagnostics.** The default Maven test suite uses isolated test data. The optional `local-index` profile reads `data/index.db` and prints page titles and excerpts. Maven captures this output in `target/local-index-reports/`. Keep the console output and reports private. Older builds may also contain excerpts in `target/surefire-reports/`.

The **token is never logged**, and Confluence **response bodies are not logged**. Where stdout/stderr output is retained (for example, captured by the host process or a terminal) is determined by the environment in which the application is run, not by the application itself.

**Telemetry.** The application contains **no telemetry, analytics, usage tracking, crash reporting, or any other mechanism** that transmits data to a third party. There are no external services contacted at runtime other than the user's Confluence instance during `sync`.

## 7. Third-party services

- **Confluence** — the only external system the application communicates with at runtime, and only the instance the user configures, and only read-only. The user is responsible for the data stored in that instance and for the access rights granted to the PAT.
- **The MCP client / AI provider** (VeAI, Cursor, or another) — the client may send tool arguments to, and receive results from, its own backend. How that data is handled is governed by the provider's own privacy policy, not by this project. The project does not control what data the MCP client sends to its own backend or how the AI provider processes that data.
- **Hugging Face** — contacted **only** when the user manually runs the `download-model.sh` script to obtain the embedding model. This is a one-time, user-initiated download of a public model file; the application itself never contacts Hugging Face.

No other third-party service is contacted by the application.

## 8. Data retention and deletion

- **Confluence data** (pages, versions, spaces) is retained in the user's Confluence instance according to that instance's own retention, versioning, and deletion settings. The application never modifies Confluence content.
- **The local index** (`data/index.db` by default) remains on the local disk of the person who runs the application until that person deletes it. The application does not delete it automatically. Deleting the file removes the local copy of the indexed content; the original pages remain in Confluence.
- **Local model files** remain on the local disk until the user deletes them.
- **stdout/stderr output** persists only as long as the surrounding environment retains it.
- **The application does not transmit the data it processes to the project author or to any project-operated service.** It runs entirely on the user's machine and talks only to the user's Confluence.

## 9. Security

The following protections are present in the implementation:

- The Confluence base URL is normalized and validated; the PAT is transmitted only as a `Bearer` header to the configured Confluence instance and is never logged or persisted.
- Input validation is applied to tool arguments: `query` must be a non-empty string, `limit` must be an integer from 1 to 20, and unknown properties are rejected by the MCP SDK validator before the handler runs.
- Indexing is limited to the configured documentation space and, when specified, its configured roots and their descendants. Checking a root or a page that moved can require reading a page from another space. Its content is excluded from indexing.
- Each page update or deletion runs in its own local transaction. A rollback restores that page’s prior state. Changes already committed for other pages remain in the index.
- No secrets are committed to the repository; the token is supplied at runtime via the environment, and the real run scripts containing it are excluded from Git.

This project does not implement, and this policy does not promise, encryption at rest, data anonymization, or automatic deletion, because none of these are part of the implementation.

## 10. Changes and contact

- This policy is updated when the behavior of the code changes in a way that affects data handling. The source of truth is the code in the repository.
- To report a privacy concern or ask a question about this project, open an issue on the project's repository: <https://github.com/yakinv/confluence-rag>.

---

*This policy describes the behavior of the open-source project. It is not a substitute for the privacy policies of the AI providers, Confluence, or the user's organization.*
