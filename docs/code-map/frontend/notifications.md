# Code map: frontend notifications

- frontend/src/features/notifications/{api.ts,index.ts}: notification types and labels, list, paged list (infinite query), unread count (30 s and on focus), mark read and mark all read hooks
- frontend/src/features/notifications/{NotificationsPage.tsx,NotificationsPage.css,NotificationsPage.test.tsx}: `/notifications` list with unread filter and per-type detail lines, Load more paging
