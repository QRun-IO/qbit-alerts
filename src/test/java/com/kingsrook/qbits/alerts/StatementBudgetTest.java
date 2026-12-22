/*
 * Copyright (c) 2026 Kingsrook, LLC
 * SPDX-License-Identifier: Apache-2.0
 */

/*
 * Copyright 2026 Kingsrook, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.kingsrook.qbits.alerts;


import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.kingsrook.qbits.alerts.api.AlertsApi;
import com.kingsrook.qbits.alerts.engine.AlertsDb;
import com.kingsrook.qbits.alerts.model.AlertsAlert;
import com.kingsrook.qbits.alerts.model.AlertsChannel;
import com.kingsrook.qbits.alerts.model.AlertsDelivery;
import com.kingsrook.qbits.alerts.model.AlertsEscalationPolicy;
import com.kingsrook.qbits.alerts.model.AlertsEscalationStep;
import com.kingsrook.qbits.alerts.model.AlertsHeartbeat;
import com.kingsrook.qbits.alerts.model.AlertsMonitor;
import com.kingsrook.qbits.alerts.model.AlertsMute;
import com.kingsrook.qbits.alerts.model.AlertsNotificationPreference;
import com.kingsrook.qbits.alerts.model.AlertsNotificationRecipient;
import com.kingsrook.qbits.alerts.model.AlertsSubscription;
import com.kingsrook.qbits.alerts.model.AlertsType;
import com.kingsrook.qbits.alerts.model.AlertsUserPreference;
import com.kingsrook.qbits.alerts.processes.AlertsScheduledSteps;
import com.kingsrook.qqq.backend.core.alerts.AlertRecordRef;
import com.kingsrook.qqq.backend.core.alerts.AlertSeverity;
import com.kingsrook.qqq.backend.core.alerts.AlertSignal;
import com.kingsrook.qqq.backend.core.alerts.AlertsInstanceMetaData;
import com.kingsrook.qqq.backend.core.alerts.NotificationAudience;
import com.kingsrook.qqq.backend.core.alerts.NotificationCategory;
import com.kingsrook.qqq.backend.core.alerts.NotificationSeverity;
import com.kingsrook.qqq.backend.core.alerts.NotificationSignal;
import com.kingsrook.qqq.backend.core.alerts.QAlertTypeMetaData;
import com.kingsrook.qqq.backend.core.exceptions.QException;
import com.kingsrook.qqq.backend.core.model.actions.messaging.SendMessageInput;
import com.kingsrook.qqq.backend.core.model.actions.messaging.SendMessageOutput;
import com.kingsrook.qqq.backend.core.model.actions.processes.RunBackendStepInput;
import com.kingsrook.qqq.backend.core.model.actions.processes.RunBackendStepOutput;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.model.metadata.QInstance;
import com.kingsrook.qqq.backend.core.model.metadata.code.QCodeReference;
import com.kingsrook.qqq.backend.core.model.metadata.messaging.QMessagingProviderMetaData;
import com.kingsrook.qqq.backend.core.modules.messaging.MessagingProviderInterface;
import com.kingsrook.qqq.backend.core.modules.messaging.QMessagingProviderDispatcher;
import com.kingsrook.qqq.backend.core.utils.JsonUtils;
import com.kingsrook.qqq.backend.module.rdbms.model.metadata.RDBMSBackendMetaData;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;


/*******************************************************************************
 ** How many SQL statements the scheduled jobs and the polled requests issue.
 ** The jobs run every few seconds to a minute around the clock, so their
 ** statement count is a constant load on the host's database: each scenario
 ** states a budget that must not grow with the number of alerts, monitors,
 ** notifications or users it holds. "Before" in the comments is the same
 ** scenario measured on 0.1.0-RC.18. Add -Dalerts.statements.dump=(scenario
 ** name) to print a scenario's statements.
 *******************************************************************************/
class StatementBudgetTest extends BaseAlertsTest
{
   private static final Logger REPORT = LogManager.getLogger("fixture.report");


   private static final String TYPE = "test.budget";



   /*******************************************************************************
    ** A provider that accepts every message.
    *******************************************************************************/
   public static class AcceptingProvider implements MessagingProviderInterface
   {
      /***************************************************************************
       **
       ***************************************************************************/
      @Override
      public String getType()
      {
         return ("alerts-budget");
      }



      /***************************************************************************
       **
       ***************************************************************************/
      @Override
      public SendMessageOutput sendMessage(SendMessageInput sendMessageInput)
      {
         return (new SendMessageOutput());
      }
   }



   /*******************************************************************************
    ** Email is configured (as on a host with an email service), and a chat
    ** channel type exists.
    *******************************************************************************/
   @Override
   protected void customizeConfig(AlertsQBitConfig config)
   {
      QMessagingProviderDispatcher.registerMessagingProvider(new AcceptingProvider());
      qInstance.addMessagingProvider(new QMessagingProviderMetaData().withName("budget").withType("alerts-budget"));
      config.withMessagingProviderName("budget").withFromAddress("alerts@example.com");
      config.withChannelType(new QCodeReference(TestSteps.RecordingChannel.class));
      TestSteps.SENT.clear();
      TestSteps.nextOutcome = com.kingsrook.qbits.alerts.delivery.DeliveryResult.Outcome.SENT;
   }



   /*******************************************************************************
    ** One declared type; every statement is recorded.
    *******************************************************************************/
   @Override
   protected void customizeInstance(QInstance instance)
   {
      AlertsInstanceMetaData.ofOrWithNew(instance).withAlertType(new QAlertTypeMetaData()
         .withName(TYPE).withLabel("Budget alert").withGroupName("budget").withDefaultSeverity(AlertSeverity.ERROR));
      ((RDBMSBackendMetaData) instance.getBackend(BACKEND_NAME)).setActionStrategyCodeReference(new QCodeReference(StatementCounter.class));
   }



   /*******************************************************************************
    ** Something to measure.
    *******************************************************************************/
   @FunctionalInterface
   private interface Work
   {
      /***************************************************************************
       **
       ***************************************************************************/
      void run() throws Exception;
   }



   /*******************************************************************************
    ** Run the work and report how many statements it issued.
    *******************************************************************************/
   private int measure(String scenario, Work work) throws Exception
   {
      StatementCounter.reset();
      work.run();
      int count = StatementCounter.count();
      REPORT.info("STATEMENTS {} total={} {}", scenario, count, StatementCounter.byTable());
      if(scenario.equals(System.getProperty("alerts.statements.dump")))
      {
         StatementCounter.statements().forEach(sql -> REPORT.info("   SQL {}", sql.replaceAll("\\s+", " ")));
      }
      return (count);
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   private QRecord insert(String table, QRecord record) throws QException
   {
      return (runtime.asSystem(() -> AlertsDb.insert(table, record)));
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   private void update(String table, QRecord record) throws QException
   {
      runtime.asSystem(() -> AlertsDb.update(table, record));
   }



   /*******************************************************************************
    ** Open alerts of the test type, one per key.
    *******************************************************************************/
   private List<QRecord> raise(int howMany) throws QException
   {
      List<QRecord> alerts = new ArrayList<>();
      for(int i = 0; i < howMany; i++)
      {
         alerts.add(runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("key-" + i).withTitle("Alert " + i)));
      }
      return (alerts);
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   private int escalateAndRemind() throws Exception
   {
      RunBackendStepOutput output = new RunBackendStepOutput();
      new AlertsScheduledSteps.EscalateAndRemind().run(new RunBackendStepInput(), output);
      return ((Integer) output.getValue(AlertsScheduledSteps.OUTPUT_COUNT));
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   private int deliver() throws Exception
   {
      RunBackendStepOutput output = new RunBackendStepOutput();
      new AlertsScheduledSteps.DeliverNotifications().run(new RunBackendStepInput(), output);
      return ((Integer) output.getValue(AlertsScheduledSteps.OUTPUT_COUNT));
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   private int evaluate() throws Exception
   {
      RunBackendStepOutput output = new RunBackendStepOutput();
      new AlertsScheduledSteps.EvaluateMonitors().run(new RunBackendStepInput(), output);
      return ((Integer) output.getValue(AlertsScheduledSteps.OUTPUT_COUNT));
   }



   /*******************************************************************************
    ** A clean TABLE_QUERY monitor of the test type.
    *******************************************************************************/
   private Integer monitor(String name, String status, boolean perRecord) throws QException
   {
      runtime.getTypeSync().syncIfNeeded();
      QRecord type = runtime.asSystem(() -> AlertsDb.first(AlertsType.TABLE_NAME, AlertsDb.eq("name", TYPE)));
      Map<String, Object> definition = Map.of("tableName", WIDGET, "labelField", "name",
         "filter", Map.of("criteria", List.of(Map.of("fieldName", "status", "operator", "EQUALS", "values", List.of(status)))));
      return (insert(AlertsMonitor.TABLE_NAME, new QRecord()
         .withValue("name", name).withValue("alertTypeId", type.getValue("id")).withValue("kind", "TABLE_QUERY").withValue("enabled", true)
         .withValue("definition", JsonUtils.toJson(definition)).withValue("perRecord", perRecord).withValue("scheduleSeconds", 60).withValue("forMinutes", 0)
         .withValue("consecutiveFailures", 0)).getValueInteger("id"));
   }



   /*******************************************************************************
    ** Email settings and one category preference for a user.
    *******************************************************************************/
   private void emailSettings(String userId, String category, String mode, int digestHour) throws QException
   {
      AlertsPreferences.ensure(runtime, loginAs(userId));
      runtime.asSystem(() ->
      {
         QRecord settings = AlertsDb.first(AlertsUserPreference.TABLE_NAME, AlertsDb.eq("userId", userId));
         AlertsDb.update(AlertsUserPreference.TABLE_NAME, new QRecord().withValue("id", settings.getValue("id")).withValue("emailAddress", userId + "@example.com")
            .withValue("timeZone", "UTC").withValue("digestHour", digestHour));
         AlertsDb.insert(AlertsNotificationPreference.TABLE_NAME, new QRecord().withValue("userId", userId).withValue("category", category)
            .withValue("emailMode", mode).withValue("emailMinSeverity", "INFO"));
         return (null);
      });
      loginAs(ADMIN);
   }



   /*******************************************************************************
    ** Open, unacknowledged alerts with nothing due (no policy, no reminder):
    ** the minute tick reads none of them and writes nothing.
    ** Before: 452 statements (9 per alert, every minute). Now: 1.
    *******************************************************************************/
   @Test
   void testEscalateAndRemindWithNothingDue() throws Exception
   {
      raise(50);
      clock.advance(Duration.ofMinutes(2));
      escalateAndRemind();
      clock.advance(Duration.ofMinutes(1));
      int count = measure("escalate.idle.50alerts", () -> assertThat(escalateAndRemind()).isZero());
      assertThat(all(AlertsAlert.TABLE_NAME)).hasSize(50).allSatisfy(row -> assertThat(row.getValueInstant("timedNotificationCheckedAt")).isNull());
      assertThat(count).isEqualTo(1);
   }



   /*******************************************************************************
    ** The same with an escalation policy and a reminder that are not due yet,
    ** and an active mute that covers something else: one read of the page.
    ** Before: 552 statements. Now: 1.
    *******************************************************************************/
   @Test
   void testEscalateAndRemindWithPolicyNotDue() throws Exception
   {
      List<QRecord> alerts = raise(50);
      QRecord policy = insert(AlertsEscalationPolicy.TABLE_NAME, new QRecord().withValue("name", "On call").withValue("enabled", true)
         .withValue("repeatAfterMinutes", 30).withValue("maxRepeats", 2));
      insert(AlertsEscalationStep.TABLE_NAME, new QRecord().withValue("policyId", policy.getValue("id")).withValue("stepOrder", 1).withValue("afterMinutes", 600)
         .withValue("targetType", "USER").withValue("userId", "viewer-1").withValue("onlyIfStatus", "OPEN"));
      update(AlertsType.TABLE_NAME, new QRecord().withValue("id", alerts.get(0).getValue("alertTypeId")).withValue("escalationPolicyId", policy.getValue("id"))
         .withValue("reminderIntervalMinutes", 600));
      insert(AlertsMute.TABLE_NAME, new QRecord().withValue("name", "Other").withValue("scopeType", "ALERT_TYPE").withValue("scopeValue", "another.type")
         .withValue("enabled", true).withValue("effect", "SILENCE_NOTIFICATIONS").withValue("startsAt", clock.instant()).withValue("endsAt", clock.instant().plusSeconds(86_400)));
      clock.advance(Duration.ofMinutes(2));
      escalateAndRemind();
      clock.advance(Duration.ofMinutes(1));
      int count = measure("escalate.policyNotDue.50alerts", () -> assertThat(escalateAndRemind()).isZero());
      assertThat(all(AlertsDelivery.TABLE_NAME)).isEmpty();
      assertThat(count).isEqualTo(1);
   }



   /*******************************************************************************
    ** Monitors that are not due cost one statement that reads no rows, whatever
    ** their number, and the upkeep that follows costs one.
    ** Before: 5 statements, reading every enabled monitor. Now: 2.
    *******************************************************************************/
   @Test
   void testEvaluateMonitorsWithNothingDue() throws Exception
   {
      for(int i = 0; i < 20; i++)
      {
         monitor("Monitor " + i, "BROKEN", false);
      }
      assertThat(evaluate()).isEqualTo(20);
      clock.advance(Duration.ofSeconds(30));
      int count = measure("evaluate.idle.20monitors", () -> assertThat(evaluate()).isZero());
      assertThat(count).isEqualTo(2);
   }



   /*******************************************************************************
    ** Due monitors whose checks are clean: one claim for all, then per monitor
    ** its check, its open alerts and its run result.
    ** Before: 185 statements. Now: 84.
    *******************************************************************************/
   @Test
   void testEvaluateDueCleanMonitors() throws Exception
   {
      for(int i = 0; i < 20; i++)
      {
         monitor("Monitor " + i, "BROKEN", false);
      }
      assertThat(evaluate()).isEqualTo(20);
      clock.advance(Duration.ofSeconds(61));
      int count = measure("evaluate.due.20cleanMonitors", () -> assertThat(evaluate()).isEqualTo(20));
      assertThat(count).isLessThanOrEqualTo(5 + 20 * 4);
   }



   /*******************************************************************************
    ** One per-record monitor that keeps firing for the same ten records.
    ** Before: 205 statements for the refresh. Now: 120.
    *******************************************************************************/
   @Test
   void testEvaluateFiringPerRecordMonitor() throws Exception
   {
      insertWidgets("BROKEN", "BROKEN", "BROKEN", "BROKEN", "BROKEN", "BROKEN", "BROKEN", "BROKEN", "BROKEN", "BROKEN");
      Integer monitorId = monitor("Broken widgets", "BROKEN", true);
      measure("evaluate.firing.open10", () -> assertThat(evaluate()).isEqualTo(1));
      clock.advance(Duration.ofSeconds(61));
      int count = measure("evaluate.firing.refresh10", () -> assertThat(evaluate()).isEqualTo(1));
      assertThat(where(AlertsAlert.TABLE_NAME, AlertsDb.eq("monitorId", monitorId))).hasSize(10).allSatisfy(row ->
      {
         assertThat(row.getValueString("status")).isEqualTo("OPEN");
         assertThat(row.getValueInteger("occurrenceCount")).isEqualTo(2);
      });
      assertThat(count).isLessThanOrEqualTo(25 + 10 * 10);
   }



   /*******************************************************************************
    ** The delivery tick with nothing to deliver, on a host with email and
    ** users who chose email and Slack.
    ** Before: 9 statements. Now: 7 (the purge runs hourly, not every tick).
    *******************************************************************************/
   @Test
   void testDeliverWithNothingDue() throws Exception
   {
      emailSettings("viewer-1", "JOB", "IMMEDIATE", 8);
      emailSettings("viewer-2", "JOB", "IMMEDIATE", 8);
      insert(AlertsNotificationPreference.TABLE_NAME, new QRecord().withValue("userId", "viewer-3").withValue("category", "JOB").withValue("slackMode", "IMMEDIATE"));
      deliver();
      clock.advance(Duration.ofSeconds(15));
      int count = measure("deliver.idle", () -> assertThat(deliver()).isZero());
      assertThat(count).isLessThanOrEqualTo(7);
   }



   /*******************************************************************************
    ** Ten users who chose a daily digest, each holding twenty notifications,
    ** outside their digest hour: nothing can be sent.
    ** Before: 11 statements. Now: 7. (The 200 rows are still read on each tick.)
    *******************************************************************************/
   @Test
   void testDeliverWithDigestBacklog() throws Exception
   {
      List<String> users = new ArrayList<>();
      for(int i = 0; i < 10; i++)
      {
         users.add("viewer-" + i);
         emailSettings("viewer-" + i, "JOB", "DAILY_DIGEST", 3);
      }
      for(int i = 0; i < 20; i++)
      {
         runtime.getNotifications().notify(new NotificationSignal("Job " + i + " finished").withCategory(NotificationCategory.JOB).withSeverity(NotificationSeverity.WARNING)
            .withAudience(NotificationAudience.users(users.toArray(new String[0]))));
      }
      deliver();
      clock.advance(Duration.ofSeconds(15));
      int count = measure("deliver.digestBacklog.10users.200recipients", () -> assertThat(deliver()).isZero());
      assertThat(all(AlertsNotificationRecipient.TABLE_NAME)).hasSize(200).allSatisfy(row -> assertThat(row.getValueString("emailStatus")).isEqualTo("NONE"));
      assertThat(count).isLessThanOrEqualTo(7);
   }



   /*******************************************************************************
    ** Sixty pending deliveries for two chat channels (two messages).
    ** Before: 317 statements. Now: 22.
    *******************************************************************************/
   @Test
   void testDeliverPendingToChannels() throws Exception
   {
      for(String name : List.of("ops", "dev"))
      {
         QRecord channel = insert(AlertsChannel.TABLE_NAME, new QRecord().withValue("name", name).withValue("label", "Chat " + name)
            .withValue("channelType", "SLACK").withValue("enabled", true).withValue("detailLevel", "STANDARD").withValue("healthStatus", "HEALTHY").withValue("consecutiveFailures", 0));
         insert(AlertsSubscription.TABLE_NAME, new QRecord().withValue("subscriberType", "CHANNEL").withValue("channelId", channel.getValue("id"))
            .withValue("scopeType", "ALL").withValue("minSeverity", "WARNING").withValue("events", "RAISED,RESOLVED").withValue("deliveryMode", "IMMEDIATE").withValue("enabled", true));
      }
      raise(30);
      assertThat(where(AlertsDelivery.TABLE_NAME, AlertsDb.eq("status", "PENDING"))).hasSize(60);
      int count = measure("deliver.pending.60rows.2groups", () -> assertThat(deliver()).isEqualTo(60));
      assertThat(all(AlertsDelivery.TABLE_NAME)).hasSize(60).allSatisfy(row ->
      {
         assertThat(row.getValueString("status")).isEqualTo("SENT");
         assertThat(row.getValueInteger("attempts")).isEqualTo(1);
         assertThat(row.getValue("claimedUntil")).isNull();
      });
      assertThat(TestSteps.SENT).hasSize(2);
      assertThat(count).isLessThanOrEqualTo(25);
   }



   /*******************************************************************************
    ** What producers send all day: resolves for alerts that are not open (a
    ** process completed, a health check passed) and heartbeats. How the queue
    ** is cut into batches depends on timing, so the budget is loose.
    ** Before: 369 statements. Now: about 33.
    *******************************************************************************/
   @Test
   void testQueuedResolvesAndHeartbeats() throws Exception
   {
      raise(2);
      runtime.getConfig().withSynchronousSink(false);
      int count = measure("sink.200resolves.50heartbeats", () ->
      {
         for(int i = 0; i < 200; i++)
         {
            runtime.getSink().resolve(new com.kingsrook.qqq.backend.core.alerts.AlertResolution(TYPE, i == 100 ? "key-1" : "not-open-" + i, "Fine"));
            if(i % 4 == 0)
            {
               runtime.getSink().heartbeat("beat-" + (i % 10), null);
            }
         }
         runtime.getSink().stop();
      });
      runtime.getConfig().withSynchronousSink(true);
      assertThat(where(AlertsAlert.TABLE_NAME, AlertsDb.eq("status", "OPEN"))).singleElement().satisfies(row -> assertThat(row.getValueString("dedupKey")).isEqualTo("key-0"));
      assertThat(all(AlertsHeartbeat.TABLE_NAME)).hasSize(5);
      assertThat(all(AlertsHeartbeat.TABLE_NAME).stream().mapToInt(row -> row.getValueInteger("beatCount")).sum()).isEqualTo(50);
      assertThat(count).isLessThanOrEqualTo(120);
   }



   /*******************************************************************************
    ** A producer raising the same open alert again and again.
    ** Before: 340 statements (17 a raise). Now: 200 (10 a raise).
    *******************************************************************************/
   @Test
   void testRepeatedRaise() throws Exception
   {
      QRecord widget = insert(WIDGET, new QRecord().withValue("name", "W").withValue("status", "OK"));
      AlertRecordRef ref = AlertRecordRef.of(WIDGET, widget.getValue("id"));
      runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("same").withRecordRef(ref));
      int count = measure("raise.repeat.20", () ->
      {
         for(int i = 0; i < 20; i++)
         {
            runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("same").withRecordRef(ref));
         }
      });
      assertThat(all(AlertsAlert.TABLE_NAME)).singleElement().satisfies(row ->
      {
         assertThat(row.getValueInteger("occurrenceCount")).isEqualTo(21);
         assertThat(row.getValueInteger("recordRefCount")).isEqualTo(1);
      });
      assertThat(runtime.asSystem(() -> AlertsDb.first(AlertsType.TABLE_NAME, AlertsDb.eq("name", TYPE))).getValueInteger("openCount")).isEqualTo(1);
      assertThat(count).isLessThanOrEqualTo(20 * 10);
   }



   /*******************************************************************************
    ** The bell every browser tab polls, and the record panel: a fixed number of
    ** statements (3 and 6, unchanged), whatever the user holds.
    *******************************************************************************/
   @Test
   void testBellAndRecordPanel() throws Exception
   {
      QRecord widget = insert(WIDGET, new QRecord().withValue("name", "W").withValue("status", "OK"));
      insert(AlertsSubscription.TABLE_NAME, new QRecord().withValue("subscriberType", "USER").withValue("userId", "viewer-1")
         .withValue("scopeType", "ALL").withValue("minSeverity", "WARNING").withValue("events", "RAISED").withValue("deliveryMode", "IMMEDIATE").withValue("enabled", true));
      for(int i = 0; i < 5; i++)
      {
         runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("panel-" + i).withRecordRef(AlertRecordRef.of(WIDGET, widget.getValue("id"))));
      }
      for(int i = 0; i < 100; i++)
      {
         runtime.getNotifications().notify(new NotificationSignal("Job " + i + " finished").withCategory(NotificationCategory.JOB).withAudience(NotificationAudience.user("viewer-1")));
      }

      loginAs("viewer-1");
      AlertsApi api = new AlertsApi(runtime);
      assertThat(api.inboxSummary().get("unreadCount")).isEqualTo(105);
      int bell = measure("bell.inboxSummary.105entries", () -> assertThat(api.inboxSummary().get("unreadCount")).isEqualTo(105));
      int panel = measure("recordPanel.5alerts", () -> assertThat(api.recordPanel(WIDGET, String.valueOf(widget.getValue("id"))).get("openCount")).isEqualTo(5));
      assertThat(bell).isLessThanOrEqualTo(3);
      assertThat(panel).isLessThanOrEqualTo(6);
   }
}
