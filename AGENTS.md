# spofify-mobile

## Repository change policy

- Data (client-owned local): breakable.
- Data (server SQL): migratable for server-owned persisted data, except library data.
- Data (server library): frozen. Treat existing library data as-is. Change it only through jobs exposed in the admin dashboard.
- Contracts (REST, WebSocket): breakable with a coordinated cutover.
- Behaviour: breakable.

For REST or WebSocket contract changes, update the server, desktop, and mobile together, including any affected schemas, generated bindings, and tests. Verify the affected flows end to end with both updated clients. Backwards compatibility is not required; old and new versions need not coexist.

## User-facing design and information

This applies to every user-facing surface in Spofify, including admin tools, setup, settings, lists, dialogs, empty and error states, and notifications.

- Build for direct understanding. Use hierarchy, grouping, familiar controls, clear labels, and visible state so users can tell what matters and what they can do without reading instructions. If prose is needed to explain the interface, improve the interface first.
- Show the information itself: a heading, value, status, or action. Trust familiar terms. Delete redundant copy rather than shortening it. No default subtitles, tooltips, or filler.
- Add short, specific context only when it changes a decision, makes a consequence clear, or helps someone recover. Put optional details on demand and implementation mechanics in docs. Preserve accessible names and states.
- Do not show retry buttons or equivalent retry actions. Automatically retry transient failures a reasonable, bounded number of times with backoff; retry writes only when safe to repeat. Stop on permanent failures or cancellation and show the resulting state without asking the user to retry.
- Review the whole surface before shipping. Remove anything the design or another label already communicates.
- Verify alignment in the rendered UI before approving a visual change. On one representative display for the platform, check shared edges, text baselines, icon and control centers, and spacing in the affected states. Use a running app, preview, or screenshots; code inspection alone is not enough. Note anything you could not verify.
- Show seek bar focus with the focus color on the control itself (thumb and active track or waveform), not with a surrounding border. This applies to all seek bars, including volume.
