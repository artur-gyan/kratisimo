# Kratisimo

**Online appointment booking for hair salons and barbershops.** Full-stack app with a customer booking flow, a staff calendar, a loyalty program and business analytics.

![Java 21](https://img.shields.io/badge/Java-21-orange) ![Spring Boot 3.5](https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F) ![PostgreSQL](https://img.shields.io/badge/PostgreSQL-Flyway-336791) ![React 19](https://img.shields.io/badge/React-19-61DAFB) ![Tailwind CSS 4](https://img.shields.io/badge/Tailwind%20CSS-4-38BDF8)

Bachelor's thesis, Department of Informatics and Telematics, Harokopio University of Athens (2026).
The interface is in Greek, because it was built for Greek salons. [Ελληνική έκδοση του README](README.el.md)

## Demo

[![Demo: a double booking is rejected, then an appointment is moved with drag and drop](docs/demo-preview.gif)](https://artur-gyan.github.io/kratisimo/)

**▶ [Watch the full 90-second demo](https://artur-gyan.github.io/kratisimo/)**

---

## Highlights

### 1. Double bookings are impossible, even under concurrent requests

A booking passes two independent checks, and both return the same `409 Conflict` to the client:

1. **Service layer.** Before saving, `BookingService` checks for any overlapping appointment of the same stylist. This gives a clear error in the normal case, but on its own it is not enough: two requests that arrive at the same moment can both pass the check before either one is saved.
2. **Database.** PostgreSQL itself refuses overlapping appointments with an `EXCLUDE` constraint, so the second of two racing requests fails no matter what the application does:

```sql
CREATE EXTENSION IF NOT EXISTS btree_gist;

ALTER TABLE appointments ADD CONSTRAINT no_overlap
    EXCLUDE USING gist (
        employee_id WITH =,
        tstzrange(starts_at, ends_at) WITH &&
    ) WHERE (status IN ('PENDING', 'CONFIRMED', 'COMPLETED'));
```

- Same stylist (`=`) and overlapping time range (`&&`) → the row is rejected (SQLSTATE `23P01`), and `GlobalExceptionHandler` maps it to `409`.
- Ranges are half-open `[start, end)`, so 10:00–10:30 and 10:30–11:00 can both exist.
- Only statuses that occupy time count. A cancelled appointment frees its slot.
- The same rules apply when staff reschedule an appointment, including drag and drop in the calendar.

### 2. Availability is calculated live

Free time slots are generated on request from each stylist's working hours (split shifts supported), time off, existing bookings, the slot size (15 minutes by default) and a minimum booking lead time. When a customer picks several services, their durations are added and rounded up to the slot size.

If the customer chooses **"anyone available"**, the system assigns a stylist who offers all the selected services, is working at that time, is free, and has the fewest booked minutes that day.

### 3. Loyalty program stored as a ledger

The owner sets the rule: after N completed visits, X% off the next booking. Each earned reward is stored with the N and X that applied when it was earned, and every appointment keeps a snapshot of its price and discount. Changing the rules later never changes rewards or prices that already exist.

### 4. Emails only for bookings that actually happened

Confirmation, cancellation and completion emails are sent by an `@Async` listener that runs **after the transaction commits** (`@TransactionalEventListener(phase = AFTER_COMMIT)`). A booking that fails or rolls back never sends an email, and sending never slows down the request.

### 5. Security and data integrity

- JWT authentication with three roles: `ADMIN`, `EMPLOYEE`, `CUSTOMER`. Guests can browse services and staff and start a booking before signing up.
- The schema is versioned with Flyway (V1–V8). Rules that Hibernate cannot generate (the `EXCLUDE` constraint, `CHECK` constraints such as rating 1–5 and start before end) are defined in the migrations, so they hold even for manual SQL.

---

## Features

| Role | What they can do |
|---|---|
| **Guest** | Browse services, staff and reviews · start a booking without an account · sign up |
| **Customer** | Book one or more services with a chosen stylist (or "anyone available") and time · view and cancel own appointments · review completed visits · track loyalty progress |
| **Stylist** | See own schedule |
| **Admin** | Day and week calendar per stylist · create appointments for registered or walk-in customers · reschedule with drag and drop · complete or cancel appointments · manage staff (working hours, split shifts, time off), services, categories and customers · loyalty rules · business settings · revenue and performance analytics |
| **Email** | Booking confirmation · cancellation by the salon · appointment completed |

---

## Screenshots

### Customer booking flow

| 1. Choose services | 2. Choose a stylist |
|---|---|
| ![Choose services](docs/screenshots/02-booking-services.png) | ![Choose a stylist](docs/screenshots/03-booking-stylist.png) |
| **3. Pick a free time slot** | **4. Booking confirmed** |
| ![Pick a time slot](docs/screenshots/04-booking-time-slots.png) | ![Booking confirmed](docs/screenshots/05-booking-confirmed.png) |

### Conflict handling

| Booking an occupied slot is rejected | Rescheduling into an occupied slot is rejected |
|---|---|
| ![Double booking rejected](docs/screenshots/09-double-booking-rejected.png) | ![Reschedule conflict](docs/screenshots/10-reschedule-conflict.png) |

### Staff and scheduling

![Day view: every stylist's schedule side by side](docs/screenshots/07-admin-day-view.png)

| Week view per stylist | Time off blocks the calendar |
|---|---|
| ![Week view](docs/screenshots/08-admin-week-view.png) | ![Time off](docs/screenshots/11-time-off.png) |
| **Split-shift working hours** | **Services and prices** |
| ![Split shifts](docs/screenshots/14-split-shift-schedule.png) | ![Services admin](docs/screenshots/16-services-admin.png) |

### Loyalty program and analytics

| Discount applied automatically | Loyalty rules set by the owner |
|---|---|
| ![My appointments with loyalty discount](docs/screenshots/06-my-appointments-loyalty-discount.png) | ![Loyalty settings](docs/screenshots/15-loyalty-settings.png) |
| **Customers' progress toward a reward** | **Revenue, popular services, staff performance** |
| ![Customers loyalty progress](docs/screenshots/13-customers-loyalty-progress.png) | ![Analytics](docs/screenshots/12-analytics.png) |

<details>
<summary>Landing page</summary>

![Landing page](docs/screenshots/01-landing.png)

</details>

---

## Tech stack

| Layer | Technologies |
|---|---|
| Backend | Java 21, Spring Boot 3.5 (Web, Security, Data JPA, Validation, Mail), JWT (jjwt), Flyway |
| Database | PostgreSQL (`btree_gist` for the overlap constraint) |
| Frontend | React 19, Vite, Tailwind CSS 4, React Router |

## Project structure

```
src/main/java/.../kratisimo/
├── controller/    REST endpoints (public, customer, employee, admin)
├── service/       Business logic: booking, availability, loyalty, analytics
├── repository/    Spring Data JPA repositories and queries
├── entity/        JPA entities
├── dto/           Request / response records and domain events
├── security/      JWT filter and user details
├── listener/      Async email listener (runs after commit)
├── exception/     Global error handling (400 / 401 / 403 / 409)
└── config/        Security, async, data seeding
src/main/resources/db/migration/   Flyway migrations V1–V8
frontend/                          React app
demo/demo_data.sql                 Demo data
http/                              API test requests
```

---

## Run locally

**Requirements:** JDK 21, Node.js 20.19+ or 22.12+, PostgreSQL.

1. Create an empty database `kratisimo_db` (user `postgres`). Flyway creates the schema on first start.
2. Set environment variables:

   | Variable | Description |
   |---|---|
   | `DB_PASSWORD` | Password of the `postgres` user |
   | `JWT_SECRET` | Base64 key of at least 256 bits, e.g. `openssl rand -base64 32` |
   | `MAIL_USERNAME`, `MAIL_PASSWORD` | Mailtrap sandbox credentials (optional; without them no emails are sent) |

3. Start the backend (port 8080):

   ```bash
   sh mvnw spring-boot:run        # Windows: mvnw.cmd spring-boot:run
   ```

4. Load the demo data once, after the backend has started:

   ```bash
   psql -U postgres -d kratisimo_db -f demo/demo_data.sql
   ```

   It adds services, staff with working hours and time off, customers, 12 weeks of appointments (completed, cancelled, upcoming), reviews and loyalty rewards.

5. Start the frontend (port 5173):

   ```bash
   cd frontend
   npm install
   npm run dev
   ```

   Open http://localhost:5173.

### Demo accounts

| Role | Email | Password |
|---|---|---|
| Admin | `admin@kratisimo.com` | `admin123` |
| Stylist | `maria@kratisimo.com` | `employee123` |
| Customer | `kostas@example.com` | `customer123` |

---

## Next steps

- Integration tests with Testcontainers, starting with concurrent booking requests against the `EXCLUDE` constraint.
- Docker Compose for one-command setup.
- English translation of the interface.

## Author

**Artur Galstyan** · [github.com/artur-gyan](https://github.com/artur-gyan)
Bachelor's thesis supervised by Kleopatra Bardaki, Harokopio University of Athens.
Code comments are in Greek, the language of the thesis.
