# Contributing

Issues and pull requests are welcome. For anything larger than a fix, open an issue first.

## Set up

Needs Java 21, and Docker to run the whole app.

```
./mvnw verify
docker compose up --build
```

## Rules for this project

- Amounts are whole paise. No floating point anywhere near money.
- A new exception type needs a hand-worked case in `EngineTest` and a fault in the generator.
- Use invented data only. Never commit real orders, payments or bank lines.

## Pull requests

Branch from `main`, keep one change per pull request, and say how you checked it. `main` takes changes only through pull requests with a green `ci` check.
