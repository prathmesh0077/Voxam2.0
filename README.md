# Voxam

Voxam runs engineering vivas from a local React and Spring Boot app. Teachers create classes, publish evaluations, and own final marks. Students join classes, submit projects, and take a text or spoken viva. PostgreSQL and local files hold the attempt history.

## Run on a Linux laptop

Install Java 21+, Maven, Node 20.19+ or 22.12+, PostgreSQL server tools, Python 3, bubblewrap, util-linux, Poppler and Tesseract. If the application JAR is already built, the launcher can use it directly. Bubblewrap needs working user and network namespaces. Poppler provides `pdfinfo`, `pdftotext` and `pdftoppm`. Install Tesseract language packs for the course materials you plan to scan. Initial dependency installation needs internet access.

```sh
./scripts/build-local.sh
export VOXAM_ADMIN_EMAIL=admin@your-college.example
read -r -s -p 'First admin password: ' VOXAM_ADMIN_PASSWORD
export VOXAM_ADMIN_PASSWORD
VOXAM_FAKE_PROVIDERS=true ./scripts/run-local.sh
```

Open [Voxam on localhost](http://127.0.0.1:8080). The launcher initializes a private PostgreSQL instance under `.voxam/postgres` and prompts for its database password. Use the same database password on subsequent runs. PostgreSQL server binaries under `.voxam/tools/postgres/bin` are picked up automatically. Use `VOXAM_PG_BIN` if its server binaries are outside the usual path. To use an existing local database instead, provide `VOXAM_DB_URL`, `VOXAM_DB_USER` and `VOXAM_DB_PASSWORD`. Flyway applies the schema at startup. The first-admin password is used only when the account table is empty. Clear it from your shell after setup.

Log in as admin to approve the teacher and student email addresses. Give each user their single-use code in person. They choose a password via **Activate account or reset password**. The teacher creates the class and gives the student the join code. Teachers can upload a PDF or PPTX under **Materials** and use it when scheduling an evaluation. Students add a ZIP or public GitHub repository in **My project**, then choose an uploaded project when they select **Start viva** for a project-based evaluation. The evaluation moves to **History** once every enrolled student has a final mark. Teachers can read the selected project’s extracted text under **Finalize marks**. To close an evaluation early, choose **Stop evaluation** in its three-dot menu. For a shorter rehearsal, choose a one-minute initial window.

## Deploy on Railway

Use one app service built from the repository root. The Dockerfile packages the React UI into the Spring Boot JAR. Add a PostgreSQL service named `Postgres` in the same Railway environment and attach a persistent volume at `/data` on the **app service** for uploads, audio and extracted text.

Set these variables on the app service before its first deployment.

```dotenv
VOXAM_DB_URL=jdbc:postgresql://${{Postgres.PGHOST}}:${{Postgres.PGPORT}}/${{Postgres.PGDATABASE}}
VOXAM_DB_USER=${{Postgres.PGUSER}}
VOXAM_DB_PASSWORD=${{Postgres.PGPASSWORD}}
```

Set `VOXAM_ADMIN_EMAIL` to the first administrator’s email and `VOXAM_ADMIN_PASSWORD` to a unique password of at least 12 characters and at most 72 UTF-8 bytes. Remove the bootstrap password after the first successful login. For live exams, set `GROQ_API_KEY`, `GROQ_MODEL` and `SARVAM_API_KEY` as described below. For a rehearsal, set `VOXAM_FAKE_PROVIDERS=true`.

Deploy the repository with these changes from GitHub or run `railway up` from the root with the CLI linked to the app service. In the app service’s **Networking** settings, generate a public domain and open its HTTPS URL. Check admin login and upload a small PDF or project ZIP before scheduling a viva. Extraction requires the runtime to permit bubblewrap’s isolated namespaces. The homepage health check verifies that the UI is served, while an upload verifies extraction.

## Live AI and speech

Set `GROQ_API_KEY` and `SARVAM_API_KEY` in the Git-ignored `.env` file or the launching shell and omit `VOXAM_FAKE_PROVIDERS`. The launcher defaults to `openai/gpt-oss-20b` when a Groq key is present. To use another Groq chat model, set `GROQ_MODEL` to one with JSON-object response support and enough input context for the configured prompt budget. Sarvam models default to `saaras:v4` and `bulbul:v3`. Override them with `SARVAM_STT_MODEL` and `SARVAM_TTS_MODEL` as needed. Use synthetic material until the college approves provider processing and retention.

Use a browser with fullscreen, microphone permission and Web Audio worklets. The text rehearsal works with deterministic local providers and no internet. The fake speech adapter returns a sample transcription and the fake examiner renders its question as text. GitHub imports and real-provider exams need connectivity. Other runtime operations use local storage and assets.

The extractor supports common engineering project files with static declaration and documentation analysis. Scanned PDFs use local OCR. On Fedora, the installed Tesseract library and English model also work without the Tesseract CLI. If a PowerPoint has image-only slides, export it as PDF to run OCR. Audio is cleaned up 30 days after the attempt’s latest closure or mark update. The data directory defaults to `.voxam`. Protect it and the matching database backup together.

## Verification

```sh
npm --prefix frontend test
mvn -f backend/pom.xml test
mvn -f backend/pom.xml -Dtest=PilotIT test
```

The integration test uses Testcontainers by default. It also accepts `VOXAM_TEST_DB_URL`, `VOXAM_TEST_DB_USER` and `VOXAM_TEST_DB_PASSWORD` for a **disposable, empty** PostgreSQL database or schema. It creates accounts, evaluations and attempts.

See [architecture decisions](docs/adr/0001-local-pilot.md) for the pilot’s implementation boundaries.
