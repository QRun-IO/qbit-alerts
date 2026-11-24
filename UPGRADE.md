# Upgrading

## Unreleased: personal rows for another user are created with an action

The user of a subscription, an alert settings row (`alerts_user_preference`) and a notification settings row (`alerts_notification_preference`) is not an editable field. It used to be set by an Alerts admin in an ordinary create (and, for subscriptions and alert settings, changed in an ordinary update). Now no save sets it:

- **A person's own create sends no user.** The row is the session user's. This now works for subscriptions and alert settings too; before, those two needed the client to send the person's own id. A client that still sends the person's own id keeps working on a QQQ core that accepts a person's value for a field that is not editable, and is refused on a core that does not: stop sending it.
- **An Alerts admin creates a row for someone else with a table action**, not with the create form: `alertsSubscribeUser` on Subscriptions, `alertsCreateAlertSettingsForUser` on My Alert Settings, `alertsCreateNotificationSettingsForUser` on My Notification Settings. Each needs `alerts.admin`, which admins already hold; nothing new to grant. Over the UI API: `POST /qqq/v1/processes/<name>/init`, then `POST /qqq/v1/processes/<name>/{processUUID}/step/input` with `values={"alertsForUserId":"<user id>", ...the row's fields by their table names...}`. A client that lists a table's processes needs no change: the action appears for admins, with its form.
- **A save that names another user, or changes a row's user, is refused** with 400, for an admin as for anyone. To move a subscription to someone else, delete it and create one for them. A client that sends a whole record back on save, with the stored user, keeps working.
- **Your own code** that inserts these rows for other users in an admin's session through `InsertAction` with the default (system) input source keeps working, as does anything written as the system user. Code that did so in a session without `alerts.admin` now gets an error on the record where the row was stored as the session user's (notification settings) or refused by the owner lock (the other two).

No schema change, no setting. Behaviour is the same on every QQQ core the qbit runs on; the actions do not depend on how the core treats a person's write of a field that is not editable.

## Unreleased: fewer statements from the scheduled jobs

1. **Nothing to add for a host that includes `alerts.changelog.sql`.** Changeset 55 (index `ix_alerts_alert_flapping`) runs with the host's next migration. A host that copied the DDL instead adds `CREATE INDEX IF NOT EXISTS ix_alerts_alert_flapping ON alerts_alert (flapping);`.
2. **No configuration.** The reference cache (types, groups, escalation policies, steps, mutes) uses QQQ core's `Memoization` and `ClusterCaches`. A host with more than one node gets changes to those tables on every node at once when it has a `ClusterBus` transport (`ClusterBusMetaData`); without one, the other nodes see a change within 60 seconds.
3. **Behavior changes to know about.**
   - `timedNotificationCheckedAt` on an alert is the last reminder or escalation attempt. It used to be rewritten (with the alert's modify date) on every open alert every minute, whether or not anything was due.
   - Updates of a type's `openCount` and `lastRaisedAt` are no longer record-audited.
   - Old notifications are purged hourly, not on every delivery tick.
   - Writes to `alerts_type`, `alerts_group`, `alerts_escalation_policy`, `alerts_escalation_step` and `alerts_mute` that do not go through QQQ (direct SQL) are seen by the engine within 60 seconds, not at once.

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
