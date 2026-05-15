# Ideas Management / Rating / Selection System

A small multi-user ideas management application built for the 6-hour assessment brief. Users can register, sign in, submit ideas, browse/filter/sort/paginate ideas, rate other users' ideas, and reviewers can move ideas through the required selection workflow.

## Setup & Run Instructions

Prerequisites:

- Java 17 or newer
- Maven 3.9 or newer

Run locally:

```bash
mvn exec:java
```

Then open:

```text
http://localhost:8080
```

Optional port override:

```bash
PORT=9090 mvn exec:java
```

Reviewer seed account:

- Email: `reviewer@example.com`
- Password: `reviewer123`

Regular users can self-register from the sign-in page.

## Tech Stack & Rationale

- Java with the built-in `com.sun.net.httpserver.HttpServer`: enough for a complete local app while keeping the dependency footprint tiny.
- Server-rendered HTML/CSS: fast to build, easy to inspect, and all rules are enforced server-side.
- File-based TSV persistence under `data/`: simple, durable across restarts, and acceptable for a local-run assessment. Text fields are Base64-encoded to keep rows robust. Idea records include reviewer attribution fields for workflow decisions.
- PBKDF2-HMAC-SHA256 password hashing using Java's standard crypto APIs: no plaintext or reversible password storage. Stored hashes use the format `pbkdf2$iterations$salt$hash`.
- In-memory session IDs with HttpOnly cookies: simple local authentication; users and app data persist, sessions do not need to survive a restart.

## Architectural Overview

The application is intentionally compact:

- `src/main/java/com/ideasapp/IdeasApp.java`: all routing, HTML rendering, validation, business rules, persistence, and password hashing.
- `IdeasApp.Repository`: loads and saves `users.tsv`, `ideas.tsv`, and `ratings.tsv`.
- `IdeasApp.Passwords`: PBKDF2 hashing and verification.
- `IdeasApp.Category` and `IdeasApp.Status`: fixed enums for category and lifecycle status.
- CSS is served from `/assets/style.css` from an embedded string to avoid separate asset plumbing.

Key protected behaviors:

- All idea routes require authentication.
- Users cannot rate their own ideas.
- Re-rating updates the existing rating for that user/idea.
- Invalid ratings, categories, empty titles, duplicate emails, and unknown transitions are rejected.
- Only reviewers can transition idea status.
- Allowed transitions are exactly `Submitted -> Under Review`, `Under Review -> Selected`, `Under Review -> Rejected`, and `Submitted -> Rejected`.
- Submitters cannot edit or delete final `Selected` or `Rejected` ideas.
- Reviewer transitions record who made the decision and when; final selected/rejected decisions may also include a note.

## How AI Tools Were Used

OpenAI Codex was used to generate and review the initial implementation, including:

- Project scaffolding and Java server structure.
- Server-rendered UI and CSS.
- Persistence design.
- Validation and workflow rule implementation.
- README drafting.

The generated code was compiled with Maven and adjusted during the build. The implementation was reviewed against the supplied functional requirements, especially the rating integrity and reviewer-only workflow rules.

## Assumptions

- Local-run is sufficient; no hosted deployment is provided.
- The reviewer role is created by a seeded account at startup if it does not already exist.
- Registered users are regular `USER` accounts.
- Idea editing and deletion are allowed while the status is `Submitted` or `Under Review`, and blocked once final.
- Search matches title and description, although only title search was required.
- Session persistence across restarts is not required; durable app data is persisted.

## Trade-offs

- The app uses a compact single-file Java implementation instead of a layered framework to fit the time-box and keep setup simple.
- File-based persistence is not intended for concurrent production workloads. It is synchronized in-process and reliable for local assessment use.
- There is no automated browser test suite. The core app was compile-verified with Maven.
- The UI is clear and responsive, but visual polish was kept secondary to correctness and complete flows.
- Session storage is in memory, so users sign in again after a server restart.

## Future Work

- Add unit and integration tests around workflow transitions, ratings, and validation.
- Move persistence to SQLite or PostgreSQL for stronger querying and concurrency.
- Split the single Java file into controller, service, repository, and view modules as the codebase grows.
- Add CSRF protection for POST forms.
- Add admin tooling for promoting users to reviewer.
- Add CSV export and top-N visualizations.
- Add richer audit history for reviewer decisions and idea edits.

## Acceptance Checklist

- Register, sign in, sign out: implemented.
- Password hashing: PBKDF2-HMAC-SHA256.
- Auth protection for idea routes: implemented.
- Idea CRUD with required attributes: implemented.
- Fixed categories and statuses: implemented as enums.
- Ratings 1-5, one per user per idea, update/remove support: implemented.
- Own-idea rating blocked: implemented in UI and server.
- Aggregate average/count display: implemented.
- Reviewer-only status transitions and notes: implemented.
- Reviewer decision attribution: implemented.
- Final ideas locked from submitter edit/delete: implemented.
- Filtering, search, sorting, first/previous/numbered/next/last pagination: implemented.
- Persistence across restarts: implemented via `data/*.tsv`.
