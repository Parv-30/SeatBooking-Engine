# How to run SeatFlow

This runs the whole project on your own computer. It is free, and no real money or real card is used.

## 1. Install these once

- Docker Desktop
- Git for Windows (it includes **Git Bash**)
- GNU Make
- Go 1.26 or newer
- Node.js 22.22 or newer

To run the tests you also need JDK 21 and Maven 3.9 or newer.

You need about 8 GB of free memory and several GB of free disk space.

## 2. Start it

1. Open Docker Desktop and wait until it says it is running.
2. Open **Git Bash** in the project folder. Do not use PowerShell: the `make` commands fail there.
3. Run these, one after another:

```bash
make up-ledger     # starts all the services, including the payment provider
make seed          # creates movie shows for the next 7 days
make web-env       # prepares the website settings
make web-dev       # starts the website
```

The first run takes a long time, because it downloads and builds everything. Later runs are much faster.

Leave the last window open: the website runs inside it.

## 3. Use it

| What | Where |
|---|---|
| The website | http://localhost:5173 |
| Emails the system sends | http://localhost:8025 |

Sign in as `customer1`. The password is the value of `DEV_USER_PASSWORD` in the file `deploy/compose/.env`, which is
created on your computer on the first run.

You can also create your own account. It asks you to click a link in an email; find that email at
http://localhost:8025. Tickets and password reset emails arrive there too.

To book a ticket: pick a film, pick a show, choose your seats, and pay with the test card details on the checkout page.

## 4. The admin console

Open a second Git Bash window and run:

```bash
cd web/site
npm run dev:admin
```

Then open http://localhost:5174/admin/ and sign in as `admin1`, with the same password as above.

Here you can search the history of every booking, see payments and refunds, add a show and cancel a show.

## 5. Stop it

Press `Ctrl+C` in the website windows, then run:

```bash
make down      # stops everything and keeps your data
make reset     # stops everything and deletes your data
```

## 6. If something goes wrong

| Problem | What to do |
|---|---|
| `'test' is not recognized` | You are in PowerShell. Use Git Bash. |
| Docker errors at the start | Open Docker Desktop and wait until it is running. |
| A port is already in use | Close the other program that uses it, or stop an older copy of this project with `make down`. |
| A download fails while building | Run the same command again. |
| No shows on the website | Run `make seed`. |

## 7. Extras

- **Real email:** add `GMAIL_ADDRESS` and `GMAIL_APP_PASSWORD` to `deploy/compose/.env`, then run `make up-realmail`.
  Run `make up-ledger` to switch back.
- **Charts and logs:** run `make up-obs`, then open http://localhost:3000. Sign in as `admin` with
  `GRAFANA_ADMIN_PASSWORD` from `deploy/compose/.env`.
- **Tests:** `make test`.

The full details are in [README.md](README.md).
