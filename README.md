# CheckDeployment — Java 21 Spring Boot + React (Vite) Cloud Run Starter

Minimal single-JAR full-stack starter configured for **Java 21**, **Spring Boot 3.5**, **React + Vite**, and **Google Cloud Run** via Cloud Buildpacks (`project.toml`, no Dockerfile required).

## Project Structure

- `pom.xml` — Java 21 + Spring Boot Web parent (`server.port=${PORT:8080}`)
- `src/main/java/com/example/app/controller/HealthController.java` — `GET /api/health` returning `{"status":"ok","timestamp":"..."}`
- `src/main/java/com/example/app/config/SpaWebConfig.java` — Serves static frontend files from `src/main/resources/static` with SPA fallback (excluding `/api/**`)
- `frontend/` — React + Vite app configured to build into `../src/main/resources/static`
- `project.toml` — Pins `GOOGLE_RUNTIME_VERSION = "21"` for Google Cloud Buildpacks

---

## Run Locally

### Option 1: Single Executable JAR (Production-like)

1. Build the React frontend into Spring Boot's static resources:
   ```bash
   cd frontend
   npm install
   npm run build
   cd ..
   ```

2. Build and run the Spring Boot JAR:
   ```bash
   mvn clean package
   java -jar target/check-deployment-0.0.1-SNAPSHOT.jar
   ```

3. Verify locally:
   - Frontend: http://localhost:8080/
   - API health check: `curl http://localhost:8080/api/health`

### Option 2: Hot-Reload Development Mode

Run backend and frontend dev servers in separate terminals (Vite proxies `/api/*` to `http://localhost:8080`):

Terminal 1 (Backend):
```bash
mvn spring-boot:run
```

Terminal 2 (Frontend):
```bash
cd frontend
npm install
npm run dev
```

Open http://localhost:5173/

---

## Deploy via Google Cloud Shell (Cloud Run + Buildpacks)

1. Push your repo (including the built `src/main/resources/static` files) to GitHub, then open **Google Cloud Shell** and clone it:
   ```bash
   git clone <YOUR_GITHUB_REPO_URL>
   cd <YOUR_REPO_DIR>
   ```

2. *(Optional)* If you edited `frontend/` in Cloud Shell, rebuild static assets before deploying:
   ```bash
   cd frontend && npm install && npm run build && cd ..
   ```

3. *(Optional)* Smoke-test locally in Cloud Shell:
   ```bash
   mvn clean package
   java -jar target/check-deployment-0.0.1-SNAPSHOT.jar
   ```
   In another Cloud Shell tab:
   ```bash
   curl http://localhost:8080/api/health
   ```

4. Set your GCP project and deploy directly from source using Cloud Buildpacks (uses `project.toml` for Java 21):
   ```bash
   gcloud config set project <YOUR_GCP_PROJECT_ID>
   gcloud services enable run.googleapis.com cloudbuild.googleapis.com artifactregistry.googleapis.com
   gcloud run deploy check-deployment \
     --source . \
     --region us-central1 \
     --allow-unauthenticated
   ```

5. Test the live Cloud Run URL returned by `gcloud run deploy`:
   ```bash
   curl https://<YOUR_SERVICE_URL>/api/health
   ```
