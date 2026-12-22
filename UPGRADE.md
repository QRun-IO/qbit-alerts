# Upgrading

## Unreleased: personal rows for another user are created with an action

The user of a subscription, an alert settings row (`alerts_user_preference`) and a notification settings row (`alerts_notification_preference`) is not an editable field. It used to be set by an Alerts admin in an ordinary create (and, for subscriptions and alert settings, changed in an ordinary update). Now no save sets it:

- **A person's own create sends no user.** The row is the session user's. This now works for subscriptions and alert settings too; before, those two needed the client to send the person's own id. A client that still sends the person's own id keeps working on a QQQ core that accepts a person's value for a field that is not editable, and is refused on a core that does not: stop sending it.
- **An Alerts admin creates a row for someone else with a table action**, not with the create form: `alertsSubscribeUser` on Subscriptions, `alertsCreateAlertSettingsForUser` on My Alert Settings, `alertsCreateNotificationSettingsForUser` on My Notification Settings. Each needs `alerts.admin`, which admins already hold; nothing new to grant. Over the UI API: `POST /qqq/v1/processes/<name>/init`, then `POST /qqq/v1/processes/<name>/{processUUID}/step/input` with `values={"alertsForUserId":"<user id>", ...the row's fields by their table names...}`. A client that lists a table's processes needs no change: the action appears for admins, with its form.
- **A save that names another user, or changes a row's user (to another user or to none), is refused**, for an admin as for anyone, and nothing of that save is stored. To move a subscription to someone else, delete it and create one for them. A client that sends a whole record back on save, with the stored user, keeps working.
- **How a refused save is answered.** The qbit's refusals of the user, of a subscription's kind and of a value that is not a declared one are bad-input errors, and a table route answers a save whose errors are all bad input with 400: that is what an admin gets, and what anyone gets on a create that names another user (the row is checked as the session user's own). An update whose id names no row the session can see is answered 404. Where QQQ's owner lock refuses the save as well (someone who is not an admin naming another user in an update of their own row), or the qbit's refusal is a permission one (muting security notices in-app, a maintenance window, a team or channel subscription by someone who is not an admin), the answer is QQQ's for a permission error on a record: 500 with the message on QQQ 4.1.0-RC.26, which this release builds against. A core that itself holds a person's save to the fields that are not editable answers 400 with its own message. Rely on the save being refused and on the message; do not rely on 400 for every refusal.
- **User ids are compared exactly.** A user is the id the session carries (`QSession.getUser().getIdReference()`), compared character for character: the same letters in another case are another user, and the qbit does not change the case of an id. The actions remove the space around the id they are given and nothing else. An id longer than the `userId` field holds (100 characters) is refused, not shortened.
- **The actions hold the admin to your field access policy.** A field the admin's session may not write (a field security lock, a field access resolver) is refused in the action as it is in a save, before anything is written.
- **Your own code** that inserts these rows for other users in an admin's session through `InsertAction` with the default (system) input source keeps working, as does anything written as the system user. Code that did so in a session without `alerts.admin` now gets an error on the record where the row was stored as the session user's (notification settings) or refused by the owner lock (the other two).

The rules of these tables, of notifications and of mutes are decided on the stored row and on what a save would leave in it. What that means for a client, and for a host's roles:

- **An update names a stored row.** The id of an update is read as the id field's type and paired with the stored row: `7`, `07` and `7.0` are the same row, as they are to the database. An update whose id names no stored row, or cannot be read as an id, is refused.
- **Choices are written exactly.** `subscriberType` is `USER`, `TEAM` or `CHANNEL`; a mute's `effect` is `SILENCE_NOTIFICATIONS` or `SUPPRESS_ALERTS`; a notification settings `category` is one of the declared categories. A value in another case, or with a space around it, is refused with a message that lists the values. A row that holds such a value from an earlier release is left as it is. A save may not be able to correct it (a subscription's `subscriberType` cannot be changed by a save): delete the row and create it again, or correct the value in the database.
- **A subscription is a user's, or a team's or channel's, and stays so.** A team or channel subscription has no user: a create of one sends no `userId` (it delivers to the team's members, or to the channel). An update that would turn a user's subscription into a team's or channel's, or the reverse, is refused: delete it and create the other kind. Team to channel still saves.
- **Maintenance windows are an admin's.** Saving a change to a mute whose effect is `SUPPRESS_ALERTS`, whichever fields the save sends, and deleting one, need `alerts.admin`. A role that should change or end maintenance windows needs `alerts.admin`; `alerts_mute.edit` and `alerts_mute.delete` without it cover silences.
- **`inAppMuted` is a yes/no however it is sent.** Text is read as the QQQ core reads a yes/no (on 4.1.0-RC.26, `true` and `yes` in any case are yes and other text is no); a number is yes unless it is zero. The row stores that yes/no, and the rule that security notices are not muted in-app is decided on it.
- **Your own code** that writes these tables in a person's session through `InsertAction`, `UpdateAction` or `DeleteAction` is held to the same rules; writes as the system user are not.

No schema change, no setting. The rules are the same on every QQQ core the qbit runs on; the actions do not depend on how the core treats a person's write of a field that is not editable.

## Unreleased: fewer statements from the scheduled jobs

1. **Nothing to add for a host that includes `alerts.changelog.sql`.** Changeset 55 (index `ix_alerts_alert_flapping`) runs with the host's next migration. A host that copied the DDL instead adds `CREATE INDEX IF NOT EXISTS ix_alerts_alert_flapping ON alerts_alert (flapping);`.
2. **No configuration.** The reference cache (types, groups, escalation policies, steps, mutes) uses QQQ core's `Memoization` and `ClusterCaches`. A host with more than one node gets changes to those tables on every node at once when it has a `ClusterBus` transport (`ClusterBusMetaData`); without one, the other nodes see a change within 60 seconds.
3. **Behavior changes to know about.**
   - `timedNotificationCheckedAt` on an alert is the last reminder or escalation attempt. It used to be rewritten (with the alert's modify date) on every open alert every minute, whether or not anything was due.
   - Updates of a type's `openCount` and `lastRaisedAt` are no longer record-audited.
   - Old notifications are purged hourly, not on every delivery tick.
   - Writes to `alerts_type`, `alerts_group`, `alerts_escalation_policy`, `alerts_escalation_step` and `alerts_mute` that do not go through QQQ (direct SQL) are seen by the engine within 60 seconds, not at once.

## Unreleased: quieter notifications

1. **Run the changelog as usual.** Changeset 56 adds the nullable `alerts_type.reopen_window_minutes` column (guarded, additive).
2. **Behavior changes to know about.**
   - A resolve no longer marks the alert's bell entry unread; the entry is updated in place ("Resolved: ..."). A subscription whose events name RESOLVED and differ from the default set keeps the old behavior. Email, Slack and webhook resolve notices are unchanged.
   - "Alert signals dropped" (`alerts.sink.overflow`) now resolves itself once the queue has stayed below half full for a minute. An installed type row keeps its stored Resolve Mode label; the behavior does not depend on it.
   - `AlertsNotices.apiKeyCreated` is removed. Delete the call; there is no replacement notice.
   - Failed and partial job notifications are sent only for runs that were not interactive (frontend steps skipped: scheduled, background, API). A run on the process screens shows its result there instead.
   - The reopen window is now per alert type: an alert type's **Reopen Window Minutes**, else `AlertsQBitConfig.withReopenWindowMinutesByTypePrefix` (default `health.` = 360 minutes), else `withReopenWindowMinutes` (default 30). A health check that blips again within 6 hours reopens the same alert and bell entry instead of creating a new one.

## Unreleased: starter defaults, setup card, table help

1. **Add the defaults changelog** after `alerts.changelog.sql` in the host's master changelog:

   ```yaml
   - include: { file: db/liquibase/qbit-alerts/alerts-defaults.changelog.sql }
   ```

   It is insert-only and guarded (row exists by name: no change; table missing: skipped), so it is safe on an installed host. It creates the `in-app` and `email` channels and the `alerts` and `other` groups only, the same rows the runtime creates on first use.
2. **Behavior changes to know about.**
   - A group's **Owner Team** is now used: an alert at WARNING or above that no subscription covers (by scope and severity) is sent to that team's members; follow-ups (resolved, reminders) go only to members who were told about the raise. Hosts that never set an owner team see no change.
   - **Default Channels** on My Alert Settings is now used for subscriptions that name no channels. The bell stays whenever In-App is not turned off; the list replaces the built-in email choice with the channels you chose (unknown ids are ignored). Hosts that never set it see no change.
   - Alert types, groups and default monitors now also sync on the first request of the bell, not only on the home or the first signal.
3. Nothing else is required. The help bundle and the Setup card need no configuration.
