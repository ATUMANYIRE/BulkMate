# BulkMate demo video script (about 2 min 45 s)

## Before recording
1. `./demo/start-demo.sh` (needs internet: it fetches products from two Rwandan stores). Restart it before every take.
2. Presenter: a normal window signed in as `aline@demo.bulkmate.local`. Second person: a **private** window signed in as `bob@demo.bulkmate.local`,
   kept visible beside it. The start script prints the password.
3. Read "What is real" below. Do not claim a store partnership or a discount the store has not given.

| Time | On screen | Say |
|---|---|---|
| 0:00 | Home page | "This is BulkMate: find something in an online store, and book it as a group." |
| 0:12 | Scroll the store products | **Problem.** "Buying one phone or one fridge, you pay the single-item price. Sellers can do better for ten buyers, but you don't have ten buyers." |
| 0:25 | Store badges, photos | **Solution.** "These products were read from the public pages of two Rwandan shops, with their listed prices. I can also paste a link from another shop." |
| 0:40 | Open *Samsung Galaxy A17* | "Eight of ten are booked. Two left. The price steps are targets the organiser is aiming for." |
| 0:55 | *Invite friends* | "I can send this link on WhatsApp so a friend books from the same page." |
| 1:05 | Book 2, pause on the confirmation | "I book two. Nothing is charged." |
| 1:18 | *Confirm booking* | "That reaches the target. The price locks and my total is calculated." |
| 1:30 | Bob's window: the pop-up and the bell | "Bob booked earlier, so Bob is told straight away." |
| 1:40 | Amber payment box | "Payment is pending. I have not been charged: mobile money is not connected yet." |
| 1:50 | My stuff, then the blender order | "An earlier group shows the rest: payment was simulated, stock allocated, ready for pickup." |
| 2:05 | Architecture slide | "A React and TypeScript web app over a Spring Boot API with PostgreSQL and Redis. Store pages are fetched with protection against server-side request forgery and respect robots rules." |
| 2:20 | Same slide | "Behind it: a durable outbox and workers, an immutable double-entry ledger, admin two-factor authentication and 248 automated backend tests." |
| 2:32 | Footer | **Limitations.** "No live MTN MoMo or Airtel Money, no agreement with these stores yet, no external security audit, some dependency vulnerabilities remain. Not production-ready." |
| 2:40 | Home | "BulkMate: book together. Next: a first partner shop and real mobile money." |

## What is real
* Real: product names, photos, descriptions and listed prices, read from jordanphonestore.rw and gizmocean.com when the demo starts.
* Synthetic: every person and booking, the lower "target" prices, the pickup point and the completed order's payment (simulator).

## If something goes wrong
* The A17 group already shows *Awaiting payments*: the data was used. Restart the script.
* "Could not fetch the demo products": check the internet connection. To reuse the last data: `KEEP=1 ./demo/start-demo.sh`.
