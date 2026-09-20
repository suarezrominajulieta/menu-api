# menu-api

A restaurant menu REST API, loosely ported from the .NET `Menu.API` of the EvoMaster
benchmark ([chayxana/Restaurant-App](https://github.com/chayxana/Restaurant-App)).

The project is a case study for research on REST API fuzzing. Two things are being
measured, and everything else in here exists to support them:

- **`multipart/form-data`.** Six endpoints take multipart bodies between them, covering
  primitive parts, file parts, array-of-file parts and an object part sent as its own
  `application/json` section, plus per-part content types declared through the schema's
  `encoding` block. Behind them sits one validation table where **every way of getting an
  upload wrong has a status code of its own** — `400`, `403`, `409`, `413`, `415` and
  `422` all mean different things here. A client that builds the body correctly and a
  client that does not can be told apart from the outside, without reading any logs.
- **JSON Patch (RFC 6902).** Three entities accept `application/json-patch+json`, and a
  patch can fail in ten distinguishable ways.

The database starts **seeded**, from the same CSV files the .NET original shipped, so a
fuzzer arriving at a freshly started instance has rows to read, delete and patch straight
away.

## Build and run

Java 21 and Maven are required.

```bash
mvn clean package
java -jar target/menu-api-sut.jar
```

The app listens on port 8080; `--server.port=0` picks an ephemeral one. Everything is
stored in an in-memory H2 database created at startup and dropped at shutdown, and the H2
console is disabled. Uploaded files go to `./pictures`, which is created on demand and
configurable through `menu.pictures.path`; a disk that will not take a file is a `500`,
and the application stays up.

`openapi.json` in the repository root is the generated schema, so a black-box run needs
nothing started. Regenerate it after changing any endpoint:

```bash
curl http://localhost:8080/v3/api-docs > openapi.json
```

Swagger UI is at `/swagger-ui.html`, and `/` redirects there.

## Endpoints

| Method | Path | Responses |
|---|---|---|
| `GET` | `/api/v1/Categories` | 200 |
| `POST` | `/api/v1/Categories` | 201 + `Location`, 400 |
| `GET` | `/api/v1/Categories/{id}` | 200, 404 |
| `PUT` | `/api/v1/Categories/{id}` | 200, 400, 404 |
| `PATCH` | `/api/v1/Categories/{id}` | 200, 400, 403, 404, 409, 422 |
| `DELETE` | `/api/v1/Categories/{id}` | 204, 404 |
| `POST` | `/api/v1/Categories/{id}/icon` | 200, 400, 403, 404, 413, 415, 422 |
| `GET` | `/api/v1/Currency` | 200 |
| `GET` | `/api/v1/Currency/{code}` | 200, 404 |
| `GET` | `/api/v1/Foods?count=&skip=` | 200, 400 |
| `POST` | `/api/v1/Foods` | 201 + `Location`, 400 |
| `GET` | `/api/v1/Foods/{id}` | 200, 404 |
| `PUT` | `/api/v1/Foods/{id}` | 200, 304, 400, 404, 409 |
| `PATCH` | `/api/v1/Foods/{id}` | 200, 400, 403, 404, 409, 422 |
| `DELETE` | `/api/v1/Foods/{id}` | 204, 404 |
| `POST` | `/api/v1/Foods/UploadFoodImage` | 200, 400, 403, 404, 409, 413, 415, 422 |
| `POST` | `/api/v1/Foods/{id}/picture` | 201, 400, 403, 404, 413, 415, 422 |
| `POST` | `/api/v1/Foods/{id}/pictures/batch` | 200, 400, 403, 404, 409, 413, 415, 422 |
| `POST` | `/api/v1/Foods/import` | 200, 400, 403, 409, 413, 415, 422 |
| `GET` | `/api/v1/FoodPictures/{id}` | 200, 404 |
| `PATCH` | `/api/v1/FoodPictures/{id}` | 200, 400, 403, 404, 409, 422 |
| `DELETE` | `/api/v1/FoodPictures/{id}` | 204, 404 |
| `PUT` | `/api/v1/FoodPictures/{id}/content` | 200, 400, 403, 404, 413, 415, 422 |
| `GET` | `/Info` | 200 (`text/plain`) |

Every path also answers `405` to a method it does not have and `415` to a body in a media
type it does not take. A `500` is never a documented answer: anything that produces one is
a fault, which is the point of pointing a fuzzer at this.

## The multipart endpoints

| # | Endpoint | What it exercises |
|---|---|---|
| 1 | `POST /Foods/UploadFoodImage` | An array of file parts next to a text part. The shape the .NET original had. |
| 2 | `POST /Foods/{id}/picture` | One file part next to two **optional** primitive parts. |
| 3 | `POST /Foods/{id}/pictures/batch` | File parts next to an **object part** sent as `application/json`, via `encoding.metadata.contentType`. |
| 4 | `POST /Categories/{id}/icon` | A file part whose content type is pinned to `image/png` by `encoding.icon.contentType`. |
| 5 | `POST /Foods/import` | A `text/csv` file part next to a **boolean** part, in front of a real parser. |
| 6 | `PUT /FoodPictures/{id}/content` | A multipart body on a **PUT**, to catch a client wired only to POST. |

Endpoint 3 refuses a request whose caption count does not match its file count, and that
branch is only reachable when the JSON part really did arrive as JSON. Endpoint 5 parses
the CSV for real and, with `dryRun=true`, walks every branch of the parser while storing
nothing.

### The validation table

Shared by all six, in `FileValidationService`:

| Check | Answer |
|---|---|
| A required part is absent | 400 |
| The part carries no `filename`, so it arrived as a form field | 400, with a message saying exactly that |
| Extension outside `.jpg .jpeg .png .gif .webp` | 415 |
| Double extension, as in `shell.png.jsp` | 415 |
| A path in the `filename`: `../`, `..\`, or absolute | 403 |
| A control character or null byte in the `filename` | 400 |
| A `filename` longer than 255 characters | 400 |
| A part content type outside the image list | 415 |
| Magic bytes that do not match the declared extension | 422 |
| An empty file | 400 |
| A file larger than 5 MB | 413 |
| More than 10 files in one request | 413 |
| The same `filename` twice in one request | 409 |

The container's own limits are set deliberately high (`10MB` per file, `50MB` per
request) so that a refusal is a visible branch in this code rather than one opaque
container error covering everything.

Nothing a client sends is ever used to build a path. A traversing `filename` is refused
**and** the stored name is safe by construction: files land under
`{timestamp}_{uuid}_{sanitised original}`, and the name the client chose survives only as
a column. This is a test bench, not a real target.

## JSON Patch

`Category`, `Food` and `FoodPicture` take `application/json-patch+json`:

```http
PATCH /api/v1/Foods/{id}
Content-Type: application/json-patch+json

[
  { "op": "replace", "path": "/price", "value": 12.5 },
  { "op": "test",    "path": "/currency", "value": "USD" },
  { "op": "remove",  "path": "/description" }
]
```

The answer is `200` with the whole patched entity. The schema declares `op` as an **enum**
rather than a free string, and gives real field names as `path` examples; without that a
fuzzer spends its budget on operations that are rejected before reaching anything
interesting.

| Situation | Answer |
|---|---|
| The entity does not exist | 404 |
| The body is not an array, or is an empty one | 400 |
| An `op` nobody has heard of | 400 |
| A malformed `path`: no leading `/`, or an invalid `~` escape | 400 |
| `move` or `copy` without a `from`, or `add`/`replace`/`test` without a `value` | 400 |
| A type that no longer fits once the patch is applied | 400 |
| Reaching for `/id`, or for a derived field such as `/pictures` or `/category` | 403 |
| `replace` or `remove` naming a field the document does not have | 409 |
| A `test` that fails | 409 |
| A `categoryId` that names nothing | 409 |
| A negative price, a blank name, or an unknown currency code | 422 |

The same mistake can land on a different code depending on how it got there, and that is
deliberate: an unknown `categoryId` is a `400` on `POST /Foods`, where it is part of a
malformed request, and a `409` through `PATCH`, where the request was fine and only
disagrees with what is stored.

## Where this diverges from the .NET original

Fidelity is a guide here, not a contract; the two versions are never compared directly.
The shape of the API is kept, and the places where the original did something expensive to
port or simply pathological are these:

| Original .NET | Here | Why |
|---|---|---|
| `Commit()` returns true only when `SaveChanges() == 1`, so a `POST` with nested children saves and then answers 400 | Saved means 2xx | Reproducing it under JPA means counting rows through Hibernate statistics, and it only ever mattered for comparing against the original |
| An absent id gives 204 on Categories and 500 on Foods (`Entry(null)`) | 404 everywhere | The 500 was a disguised null dereference; 404 is just as much a branch and a good deal cleaner |
| Paging in the path, `/Foods/{count?}/{skip?}`, colliding with `/Foods/{id}` and answering 500 on an ambiguous route | `?count=&skip=` | The collision made `GET /Foods/{id}` unreachable, and that endpoint is where PATCH and the uploads start |
| A negative `count` or `skip` reaches the database and comes back as a 500 | 400 with an `ErrorDto` | An explicit branch instead of a driver error |
| `POST` answers 200 with no body | 201 with a `Location` | It hands back the id of what was just created, which every PATCH and upload then needs |
| Unhandled exceptions escape as bare 500s | `ApiExceptionHandler` with an `ErrorDto` | Expected failures get their 4xx; **unexpected ones still escape as 500s**, deliberately, because those are the faults worth reporting |
| `FoodPictureDto` maps back by storing the whole `filePath` as the file name | The `/pictures/` prefix is stripped on the way in | The original round trip kept prefixing itself |
| `Category.ShortName` is `[NotMapped]` and in no DTO | Dropped | It was never reachable |
| No currency lookup is exposed, though `GetByCode` exists | `GET /Currency/{code}` | A free 200/404 pair out of code that was already there |
| No icon on a category | `iconPath`, set by endpoint 4 | Without it the icon upload has no observable effect |
| `FoodPictureDto` is `{id, filePath}` only | `GET`/`PATCH /FoodPictures/{id}` answer with the fuller record | `{id, filePath}` is entirely server-owned, which would leave the PATCH endpoint nothing to patch |

The 20 `.jpg` files the original shipped under `wwwroot/pictures/` are **not** carried
here. The seed records their names, so `/pictures/1.jpg` names a file that was never
written; nothing in this API serves those bytes back, so nothing depends on them.

## Tests

```bash
mvn test
```

104 integration tests over `MockMvc`, at least one per row of both tables above. They are
the safety net and they also document the contract.

## Layout

```
src/main/java/org/menu/api/
  config/       OpenApiConfig, JacksonConfig, WebConfig, MultipartConfig
  controller/   the five controllers, ApiExceptionHandler, MultipartParts
  domain/       Category, Food, FoodPicture              (JPA entities)
  dto/          what the API speaks, including the form/ classes that carry
                the multipart schemas
  mapper/       ModelsMapper
  repository/   Spring Data JPA
  service/      the business rules, the file rules, the patch rules, the seed
src/main/resources/setup/                                (categories.csv, dishes.csv)
```

The jar is named `menu-api-sut.jar` and the base package is `org.menu.api`, both of which
are what an EvoMaster driver would expect. No driver lives here: this repository is the
application only.
