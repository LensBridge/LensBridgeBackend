<p align="center">

# LensBridge Backend 

![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.16-blue)
![Java](https://img.shields.io/badge/Java-21-orange)
![Maven](https://img.shields.io/badge/Maven-3.9-red)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-blue)

</p>

> A backend service for LensBridge, a platform for managing crowdsourced boardEvent photos and videos.

LensBridge is the _ultimate_ platform for collecting and sharing photos from events. Whether you're organizing a conference, a concert, or a community gathering, LensBridge makes it easy to gather and showcase photos from attendees. This backend service provides the core functionality for user management, event management, and upload handling, all while ensuring security and scalability. 

## Getting Started

### Prerequisites

- Java 21 or higher
- Maven 3.9 or higher (Or use the wrapper)
- Some form of SQL distribution (PostgreSQL, MySQL, etc.) - I use PostgreSQL in prod and SQLite for local development.
- Cloudflare R2 (Or any S3-compatible storage service) for file storage: two buckets, see [Storage](#storage)
- (Optional) SMTP server for email notifications

### Setup - Local Development

1. Clone the repository:

    ```bash
    git clone https://github.com/LensBridge/LensBridgeBackend.git
    ```

2. Create the `application.properties` file:

    ```bash
    cp src/main/resources/application.properties.example src/main/resources/application.properties
    ```

    Then edit `application.properties` to configure your database connection, R2 credentials, and other settings.

    > I suggest using SQlite for local development to avoid the overhead of setting up a full database. Just change the datasource URL to `jdbc:sqlite:lensbridge.db` and remove the username/password. The dependency is already included in the project.

3. Build the project using Maven:

    ```bash
    mvn clean install
    ```

4. Run the application:

    ```bash
    mvn spring-boot:run
    ```

5. Access the API at `http://localhost:8080/api/`.

And that's it! You now have a running instance of the LensBridge backend. Pair this with the frontend application to create a complete LensBridge experience.

## Deployment

This project utilizes Docker for containerization, making it easy to deploy on any platform that supports Docker (AWS, Heroku, DigitalOcean, etc.). A `Dockerfile` is included in the repository. To build and run the Docker container, use the following commands:

```bash
docker compose up --build
```

...aaaand that's it. Pretty anti-climactic. Make sure to include your SSL certs in the `docker/nginx/certs` directory and configure the environment variables accordingly. Once the container is running, the API will be accessible at `https://localhost/api/`.

The app container publishes port 8085 on `127.0.0.1` only (override with `LENSBRIDGE_BIND_ADDRESS`); put nginx in front of it with `docker/nginx/nginx.conf`. The app takes the client address from `X-Forwarded-For` only when the connection comes from a trusted proxy (`server.forward-headers-strategy=native`, see `application.properties.example`), so rate limits and audit logs cannot be steered by a client's own headers.

## Storage

Media lives in two R2 buckets:

| Bucket | Setting | Holds | Access |
| --- | --- | --- | --- |
| Public | `cloudflare.r2.bucket-name` | Board posters | Served to anyone under `cloudflare.r2.public-url` (a custom domain) |
| Private | `cloudflare.r2.private-bucket-name` | People's media submissions and their thumbnails | No public access. Reached only through short-lived signed URLs |

Set up the private bucket with **no custom domain and the `r2.dev` URL turned off**. R2 checks a signed URL only on its S3 endpoint (`<account-id>.r2.cloudflarestorage.com`); on a custom domain the signature is ignored and the file is served to anyone. Browsers upload straight to the private bucket and the frontend downloads from it with `fetch` (the Download buttons, HEIC previews), so give it a CORS rule allowing `GET`, `HEAD` and `PUT` from the frontend's origin, with `Content-Type` as an allowed header. A frontend Content Security Policy must allow images from the S3 endpoint.

Without `cloudflare.r2.private-bucket-name`, submissions fall back to the public bucket and the app warns at startup.

**Moving to two buckets.** Submissions uploaded before the split sit in the public bucket. To move them, deploy with both `CLOUDFLARE_R2_PRIVATE_BUCKET_NAME` and `LENSBRIDGE_STORAGE_MOVE_LEGACY_UPLOADS=true`. At startup the app copies everything under `images/` and the thumbnail folder to the private bucket under the same keys, checks each copy's size, and only then deletes the public copy. Posters are untouched. It is safe to restart with the flag still on, and you can turn it off once the startup log reports 0 moved and 0 failed. Until the move has run, older uploads are not found.

**Presigned uploads** are tracked in the `pending_uploads` table from presign until completion. A restart between the two steps no longer breaks an upload. Every 10 minutes a sweeper deletes the object of any upload that was presigned but never completed.

## API Documentation

This project uses SpringDoc OpenAPI to generate API documentation. Once the application is running, you can access the API docs at:

```
http://localhost:8080/swagger-ui.html
```

Consider disabling this in production. This _is_ an open source project, though; Not sure how effective that would be.

A local copy lives in [`openapi.yaml`](openapi.yaml). It is the contract the LensBridge frontend, the MusallahBoard app and the board agent generate their clients from, and CI fails when it no longer matches the controllers. After changing a request or response shape, regenerate it and commit the result:

```bash
./mvnw -P openapi verify -DskipTests
```

This boots the app with the placeholder settings in `tools/openapi-gen.properties`, so it does not need your own `application.properties`.