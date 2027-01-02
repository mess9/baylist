# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

BayList is a Spring Boot Telegram bot (https://t.me/buylistFABot) that takes a shopping or to-do list typed in Telegram, sorts each line into a category using the user's own dictionary, and creates the tasks in the user's Todoist project `buylist`. Users can also send tasks to friends who have Todoist set up.

Stack: Java 25, Spring Boot 4.2 (Jackson 3, `tools.jackson.*`), telegrambots 10.4 (long polling), Spring Data JDBC (not JPA; entities are records), PostgreSQL + Liquibase, OpenFeign (Todoist), Spring AI 2.1 (category suggestions, via OpenRouter), Spring Security + JWT, Spring Cache. There is also a SolidJS/Vite frontend in `frontend/`.

`readme.md` is out of date: it still describes Oracle, JPA and OpenAI. Trust the code and this file over it.

## Commands

```bash
mvn package -DskipTests=true          # build (this is what CI runs)
mvn spring-boot:run                   # run the bot
mvn test                              # all tests
mvn test -Dtest=DictionaryTest        # one class
mvn test -Dtest=DictionaryTest#testSplitInputTasks   # one method
mvn allure:serve                      # Allure report from target/allure-results
```

Frontend (`frontend/`): `npm run dev`, `npm run build`, `npm run storybook`.

Environment variables: `TOKEN_TG` (required at startup, because the `TelegramClient` bean in `TelegramConfig` is built from it), `POSTGRES_DB_PASSWORD`, and optionally `JWT_SECRET` (base64, at least 256 bits; without it JWTs are signed with a random key, so they die on restart) and `JWT_EXPIRATION`. Category suggestions need `OPENAI_TOKEN` (an OpenRouter key; without it the bot runs but suggests nothing); `OPENAI_BASE_URL` and `OPENAI_MODEL` override the defaults in `application.yml`. `.env-local` (gitignored) keeps these values for local use; the app does not read it by itself.

## Things to know before running anything

- **There is no local or test database profile.** `application.yml` points the datasource at the remote PostgreSQL server (`152.70.174.74:5432/buylist`), and `src/test/resources/application.yaml` does not override it. Running the app or the tests uses that shared database and calls the real Todoist API.
- Tests are `@SpringBootTest` integration tests built on `BaseTest`. They get a Todoist token by loading the developer's user (`FIL_USER_ID`) from the database (`@FilToken` → `DefaultToken`). Projects, sections and tasks created through `TodoistFeignClient` are recorded by the AspectJ aspect `CatchCreatedEntity` (`src/test/resources/META-INF/aop.xml`) and deleted in `ClearTestData` after all tests.
- Surefire adds `-javaagent` flags for mockito-core and aspectjweaver; their paths are resolved by `maven-dependency-plugin:properties`, so versions are not hard-coded.
- If javac crashes with `"this.hashes" is null`, it is hiding an ordinary compile error. Run `javac` directly to see it.
- JUnit runs test classes and methods in parallel (`junit-platform.properties`), so tests must not depend on shared mutable state.

## Architecture

### Update pipeline (`telegram/Bot.java`)

For each Telegram update, `Bot.consume` runs these steps in order:
1. Wraps the update in `ChatValue`, which carries the request and the reply (`message`, `editMessage`, `forwardMessage`) through the whole pipeline.
2. Calls `UserService.checkUser`, which loads or creates the `User` and their `Dialog`. New users start in `State.START`.
3. Calls `CommandChecker.checkCommandInput`, which maps slash and keyboard commands (the `Commands` enum) to a `State`. Callbacks skip this step.
4. Calls `stateHandlers.get(state).handle(chatValue)`, then answers the callback query (`ChatValue.callbackAnswer` is an optional alert), saves the user, attaches the default menu, and sends the reply. A callback may leave the reply empty; then nothing is sent.
5. Never leaves the user without an answer: any exception becomes an apology, and a handler that set no reply becomes "button no longer works" or "didn't understand". If silence is intended, call `ChatValue.setSilent(true)`. If Telegram rejects a reply (bad HTML, too long, message can't be edited), it is resent as plain text.

Escape user text (tasks, categories, names) with `Util.escapeHtml` in HTML replies. `BotNeverSilentTest` runs every button and command in every `State` with real handlers, without the database or Todoist; run it after changing handlers.

### State machine

- `State` is stored per user in the `dialogs` table. `ChatValue.getState()` loads it lazily, and **`ChatValue.setState()` writes it to the database immediately** through `DialogService`.
- Handlers implement `DialogHandler` and are wired by hand in the `Map<State, DialogHandler>` bean in `telegram/handler/config/StateHandlerConfig`. **A new handler must be registered there**, and its command added to `CommandChecker` if it has one. Every `State` must have a handler: `Bot` looks it up with `stateHandlers.get(state)`, so a state without one throws a null-pointer exception. When removing a `State`, add a migration that moves users out of it in `dialogs`, because an unknown enum value breaks loading the dialog.
- `Bot.consume` ignores updates that are neither a message nor a callback (blocking the bot, edited messages, and so on).
- Inline-button callbacks are defined in the `Callbacks` enum, and handlers dispatch on them. `MenuService` and `TgButtonService` build the keyboards.

### Task submission

`DefaultHandler` → `TodoistService.sendTasksToTodoist`:
1. `syncBuyListData` fetches the projects, sections and tasks of the Todoist project named `buylist` (case-insensitive). It mirrors the tasks into the `tasks` table (`TaskService.syncTasks`) and stores the snapshot in the in-memory `todoistStateMap`.
2. `DictionaryService.splitInputTasks` splits the input on newlines. `parseInputWithDict` then assigns each line to a category by **exact, case-insensitive match** against the variants in that category. Lines that match nothing go to `UNKNOWN_CATEGORY` (`"other"`).
3. Categories map to Todoist sections. Missing sections are created, and tasks already in the project are not added again. Section and task names are compared ignoring case, and new tasks are added in lower case, however the user typed them. Dictionary categories and variants are stored in lower case (`DictionaryService.normalize`).
4. All of this goes to Todoist in one `/sync` request through `TodoistSync.execute`. New sections get a `temp_id` that the tasks refer to. Tasks Todoist rejects are listed separately in the reply.
5. When a dictionary variant is added later, `changeCategoryForExistTasks` moves existing tasks into the matching section (`item_move`, so comments and due dates survive).

### Category suggestions (`service/suggestion`)

1. `sendTasksToTodoist` returns the newly added tasks that have no category. `DefaultHandler` puts the call to `SuggestionService.suggest` into `ChatValue.afterReply`, which `Bot` runs after the reply is sent. `suggest` is `@Async`, and a model failure is only logged.
2. Suggestions are off by default (`users.suggest_categories`, toggled in the dictionary menu). Both the sender and the recipient must have them on, because the recipient's dictionary words go to the model too.
3. `CategoryClassifier` asks the model with a strict JSON schema. Keep the field order `id`, `task`, `category`: with the category first, or without the repeated task text, the model shifts answers between tasks. Answers whose id and text disagree are dropped.
4. `SuggestionDialog` is one message edited category by category. Dialogs live in memory only (lost on restart, expire after a day). Their buttons (`suggest:<id>:<step>:<action>`) are routed by `Bot` to `SuggestionHandler` in any `State`; the step number guards against double taps.
5. "Yes" calls `DictionaryService.learnVariants`, which updates the recipient's dictionary and moves the tasks in Todoist in one transaction.

### Shopping list with checkmarks (`ShopHandler`, `ShopService`)

1. `/shop` or a "🛒 в магазин" button sends one Rich Message (`sendRichMessage`, HTML): category headings and one left-aligned `<tg-button style="link">` per task, with "обновить" and "готово" as a normal inline keyboard below. Ordinary inline buttons cannot be left-aligned, so do not go back to them. Button text allows no tags, so bought items are struck through with U+0336 (`strike`; `parse` removes it). A tap puts the mark into `MarksBuffer` and is confirmed by a toast (`ChatValue.callbackToast`); the message itself is edited once, 700 ms after the last tap (`ChatValue.editAfterTaps`, `DelayedEdits`), because Telegram for Android drops taps on a message while the edit animation runs. Do not edit it on every tap. If Telegram rejects the rich message, `Bot` sends it as plain text.
2. Buttons are `shop:<ownerId>:<action>[:<taskId>]`, routed by `Bot` to `ShopHandler` in any `State` (also the text `/shop`; `CommandChecker` only sets `DEFAULT`). Access is rechecked on each tap through `checkRecipients`, so friends can also tick off tasks.
3. The list state lives in the message itself (button text and action): `ShopService.parse` rebuilds `ShopList` from the `RichMessage` that arrives with the tap, so the list survives a restart. Keep `html` and `parse` in step. `ShopHandler.shownLists` keeps the latest list because on fast taps Telegram sends one without the previous marks.
4. `MarksBuffer` sends the marks as one `/sync` request (`TodoistSync.send`, up to 100 commands) a minute after the last tap, at most 5 minutes after the first, or right after "готово". `syncBuyListData` flushes it first, otherwise bought tasks would look open. A failed request is retried with the same command UUIDs; marks that Todoist rejects are reported in the chat. The buffer is in memory: a normal stop flushes it, a crash loses it.
5. A tap must not call Todoist or resync the project; only opening and "обновить" do. `MAX_TASKS` caps the list (Telegram allows 500 blocks per message); keep callback data under 64 bytes.

### Other notes

- **Todoist client:** `api/TodoistFeignClient` calls the Todoist **v1 API** (`todoist.baseUrl` = `https://api.todoist.com/api/v1`; the REST v2 API was retired). Pass the token as `"Bearer " + token` (`User.bearerToken()`). Errors go through `FeignErrorDecoder` → `TodoistApiException`.
  - **Write through `TodoistSync`, read through REST.** `execute` splits commands into batches of 100, repeats a failed batch once with the same UUIDs (Todoist skips commands it has already run) and returns the rejected commands: one rejected command does not fail the request, so always check the result. Reads stay on REST because `/sync` is missing from Todoist's OpenAPI contract and its full sync can lag for big accounts.
  - Models hold only the fields the bot uses, and unknown fields are ignored (`ToJson`). A missing `results` or `sync_status` is an error, not an empty result.
  - `TodoistContractTest` checks client methods and model fields against `src/test/resources/todoist/openapi.json`, a trimmed copy of https://developer.todoist.com/openapi.json. Run it with `-Dtodoist.contract=https://developer.todoist.com/openapi.json` to check against the live contract. It also fails on fields Todoist marks as deprecated. In tests use the app's mapper (`ToJson.getObjectMapper()`), not Spring Boot's.
  - `TodoistSyncLiveTest` runs five tasks through the real Todoist (add, move, rename, close, reopen, delete) in a temporary project that it deletes afterwards. It needs only the `TODOIST_TOKEN` environment variable, no database, and is skipped without it.
- **Caches:** `user`, `dict` and `categories` use Spring Cache. Within the same class, `DictionaryService` calls its own cached methods through `context.getBean(DictionaryService.class)` (the `self` pattern) so the cache proxy is not bypassed. Keep this pattern, and evict the `dict`/`categories` caches whenever the dictionary changes.
- **Friends:** `FriendsDao` uses `JdbcClient` with hand-written SQL instead of a repository, and the friend relationship goes both ways. `TodoistService.checkRecipients` decides who receives the tasks.
- **REST API:** `AuthController` (`/api/auth/telegram`), `TaskController` (`/tasks`), `UserController` (`/user`). `/api/auth/telegram` issues a JWT only after `TelegramAuthService` checks the Login Widget signature and `auth_date`; anything else gets 401. `/tasks` and `/user` work only on the caller's own data (the Telegram id from the JWT), never take a user id as a parameter, and never return `todoist_token` (`@JsonIgnore` on `User`). Only `/api/auth/**` and `/actuator/health` are public.
- **Constants (`dto/Constants`):** `BUYLIST_PROJECT = "buylist"`, `UNKNOWN_CATEGORY = "other"`, `FIL_USER_ID` (the developer's Telegram ID; tests use this account's Todoist token).
- **Telegram limits:** see `src/main/resources/telegram_limits.md`. Long output is paged at `LIMIT_CHAR_FOR_ONE_PAGE = 4000` characters.

## Database

- Liquibase changelog: `src/main/resources/db/changelog/db.changelog-master.xml`, with migrations in `migrations/` (numbered YAML files). Add a new numbered file; do not edit applied ones.
- Repositories are Spring Data JDBC `CrudRepository` interfaces over `@Table` records in `db/entity`.

## Deployment

- `.github/workflows/deploy.yml` runs on every push to `master`. It builds with tests skipped, copies the jar over SCP and restarts the `buylist.service` systemd unit, then waits up to two minutes for `/actuator/health/liveness` and fails if the bot is not up. **The jar name `baylist-0.0.7.jar` is hard-coded in the workflow**, so update it whenever the `pom.xml` version changes.
- The jar is uploaded as `.jar.new` and then moved into place. Never overwrite the jar of the running bot: it loads classes from it lazily and stops answering.
- The frontend is deployed by a separate workflow when a `front_v*` tag is pushed (built with npm on the server and served by nginx).

## Conventions

- Lombok everywhere: `@RequiredArgsConstructor`, `@FieldDefaults(makeFinal = true, level = PRIVATE)`, `@Slf4j`. Code is mostly indented with tabs.
- User-facing bot text, comments and commit messages are in Russian.
