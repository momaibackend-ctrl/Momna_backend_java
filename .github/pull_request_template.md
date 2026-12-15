## What and why

<!-- One or two paragraphs: the problem and the change. Link the ticket. -->

## Changes

<!-- The main changes, grouped. Say which ones are mechanical (renames, moves) so the reviewer can skim them. -->

-

## How to review

<!-- Where to start, which files matter, what can be skimmed. -->

## How it was tested

<!-- Commands run and their result; manual checks. "./gradlew clean test bootJar" runs the E2E tests only with Docker. -->

- [ ] `./gradlew clean test bootJar`

## Impact and risks

<!-- Delete the lines that do not apply. -->

- Database: new migration `V<nnnnn>__...` / none. Existing databases must be recreated: yes / no.
- API contract (`openapi*`, `contracts/`, `postman/`): changed and kept in step / unchanged.
- Configuration and environment variables: new or changed / none.
- Product decisions (handoff §5: safety, absence is not "no", 18+, medical texts): affected / not affected.

## After merge

<!-- Actions needed outside the code: recreate a database, set a variable, notify a team. Or "nothing". -->
