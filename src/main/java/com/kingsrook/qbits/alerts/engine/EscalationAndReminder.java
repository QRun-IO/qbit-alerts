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

package com.kingsrook.qbits.alerts.engine;


import java.io.Serializable;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import com.kingsrook.qbits.alerts.AlertsRuntime;
import com.kingsrook.qbits.alerts.model.AlertsAlert;
import com.kingsrook.qbits.alerts.model.AlertsEvent;
import com.kingsrook.qbits.alerts.model.AlertsPossibleValues.EventType;
import com.kingsrook.qbits.alerts.model.AlertsPossibleValues.MuteEffect;
import com.kingsrook.qbits.alerts.model.AlertsPossibleValues.ScopeType;
import com.kingsrook.qbits.alerts.model.AlertsPossibleValues.Status;
import com.kingsrook.qqq.backend.core.actions.QBackendTransaction;
import com.kingsrook.qqq.backend.core.context.QContext;
import com.kingsrook.qqq.backend.core.exceptions.QException;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QCriteriaOperator;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QFilterOrderBy;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QQueryFilter;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QueryInput;
import com.kingsrook.qqq.backend.core.model.data.QRecord;


/*******************************************************************************
 ** Timed notifications for open, unacknowledged alerts. Progress and fan-out
 ** commit together per alert. Run on one scheduler node, like the other jobs.
 **
 ** A tick reads only the alerts something can be due for (their type has a
 ** reminder interval, their type or group has an enabled escalation policy, or
 ** they are CRITICAL, which reminds hourly by default) and decides from the
 ** row and AlertsReferenceCache whether anything is due now. Only then does an
 ** alert take its own transaction (apply), which re-reads it and checks again.
 ** An alert with nothing due is not written: timedNotificationCheckedAt
 ** records the minute of the last attempt, which is what stops a second
 ** attempt in the same minute.
 *******************************************************************************/
public class EscalationAndReminder
{
   private static final int PAGE_SIZE = 100;

   private static final int DEFAULT_CRITICAL_REMINDER_MINUTES = 60;

   private final AlertsRuntime runtime;



   /*******************************************************************************
    ** Use the installed runtime, including its controllable clock.
    *******************************************************************************/
   public EscalationAndReminder(AlertsRuntime runtime)
   {
      this.runtime = runtime;
   }



   /*******************************************************************************
    ** Read bounded pages of the alerts that can have something due. A persisted
    ** checkpoint makes repeated ticks harmless, including attempts with no
    ** eligible recipients. Serialize this runtime's ticks.
    *******************************************************************************/
   public int runDue() throws QException
   {
      synchronized(runtime)
      {
         return (runtime.asSystem(() ->
         {
            Instant      now        = runtime.now();
            QQueryFilter candidates = candidates(now);
            int          changed    = 0;
            int          lastId     = 0;
            while(true)
            {
               List<QRecord> alerts = AlertsDb.query(AlertsAlert.TABLE_NAME, candidates.clone()
                  .withCriteria("id", QCriteriaOperator.GREATER_THAN, lastId)
                  .withOrderBy(new QFilterOrderBy("id", true)).withLimit(PAGE_SIZE));
               for(QRecord alert : alerts)
               {
                  lastId = alert.getValueInteger("id");
                  if(mayBeDue(alert, now))
                  {
                     changed += process(lastId);
                  }
               }
               if(alerts.size() < PAGE_SIZE)
               {
                  break;
               }
            }
            return (changed);
         }));
      }
   }



   /*******************************************************************************
    ** Open, unacknowledged alerts not attempted this minute, narrowed (when the
    ** reference tables are held in memory) to those a reminder or an escalation
    ** can apply to. Everything here is checked again per alert.
    *******************************************************************************/
   private QQueryFilter candidates(Instant now) throws QException
   {
      QQueryFilter filter = AlertsDb.eq("status", Status.OPEN.name())
         .withCriteria("acknowledgedAt", QCriteriaOperator.IS_BLANK)
         .withSubFilter(new QQueryFilter().withBooleanOperator(QQueryFilter.BooleanOperator.OR)
            .withCriteria("timedNotificationCheckedAt", QCriteriaOperator.IS_BLANK)
            .withCriteria("timedNotificationCheckedAt", QCriteriaOperator.LESS_THAN, now.truncatedTo(ChronoUnit.MINUTES)));

      AlertsReferenceCache reference = runtime.getReference();
      List<QRecord>        types     = reference.types();
      List<QRecord>        groups    = reference.groups();
      List<QRecord>        policies  = reference.policies();
      if(types == null || groups == null || policies == null)
      {
         return (filter);
      }

      Set<Integer> enabledPolicies = new HashSet<>();
      for(QRecord policy : policies)
      {
         if(Boolean.TRUE.equals(policy.getValueBoolean("enabled")))
         {
            enabledPolicies.add(policy.getValueInteger("id"));
         }
      }
      List<Serializable> typeIds = new ArrayList<>();
      for(QRecord type : types)
      {
         Integer interval = type.getValueInteger("reminderIntervalMinutes");
         if(canNotify(type) && ((interval != null && interval > 0) || enabledPolicies.contains(type.getValueInteger("escalationPolicyId"))))
         {
            typeIds.add(type.getValueInteger("id"));
         }
      }
      List<Serializable> groupIds = new ArrayList<>();
      for(QRecord group : groups)
      {
         if(enabledPolicies.contains(group.getValueInteger("escalationPolicyId")))
         {
            groupIds.add(group.getValueInteger("id"));
         }
      }

      QQueryFilter applicable = new QQueryFilter().withBooleanOperator(QQueryFilter.BooleanOperator.OR)
         .withCriteria("severity", QCriteriaOperator.EQUALS, "CRITICAL");
      if(!typeIds.isEmpty())
      {
         applicable.withCriteria("alertTypeId", QCriteriaOperator.IN, typeIds);
      }
      if(!groupIds.isEmpty())
      {
         applicable.withCriteria("groupId", QCriteriaOperator.IN, groupIds);
      }
      return (filter.withSubFilter(applicable));
   }



   /*******************************************************************************
    ** Whether apply could do anything for this alert now, decided from the row
    ** and the reference tables alone. False only when apply would return
    ** without an attempt; anything that needs more than that (a record or table
    ** mute, a reopened alert's step, a repeat of the final step) is true, and
    ** apply decides.
    *******************************************************************************/
   private boolean mayBeDue(QRecord alert, Instant now) throws QException
   {
      AlertsReferenceCache reference = runtime.getReference();
      QRecord              type      = reference.type(alert.getValue("alertTypeId"));
      if(type == null || !canNotify(type) || Boolean.TRUE.equals(alert.getValueBoolean("muted")) || Boolean.TRUE.equals(alert.getValueBoolean("flapping")))
      {
         return (false);
      }

      List<QRecord> mutes = new ArrayList<>(reference.activeMutes(now, MuteEffect.SILENCE_NOTIFICATIONS));
      mutes.addAll(reference.activeMutes(now, MuteEffect.SUPPRESS_ALERTS));
      if(!mutes.isEmpty())
      {
         for(QRecord mute : mutes)
         {
            String scope = mute.getValueString("scopeType");
            if(ScopeType.TABLE.name().equals(scope) || ScopeType.RECORD.name().equals(scope))
            {
               return (true);
            }
         }
         if(runtime.getRouter().isMuted(AlertsEngine.AlertTarget.of(alert, Set.of()), mutes))
         {
            return (false);
         }
      }

      QRecord policy = reference.policy(policyId(alert, type));
      if(policy != null && Boolean.TRUE.equals(policy.getValueBoolean("enabled")))
      {
         int     level = alert.getValueInteger("escalationLevel") == null ? 0 : alert.getValueInteger("escalationLevel");
         QRecord step  = nextStep(policy.getValue("id"), level);
         if(step == null)
         {
            Integer interval   = policy.getValueInteger("repeatAfterMinutes");
            Integer maxRepeats = policy.getValueInteger("maxRepeats");
            if(level != 0 && interval != null && interval > 0 && maxRepeats != null && maxRepeats > 0)
            {
               return (true);
            }
         }
         else if(stepIsUsable(step))
         {
            Integer reopens = alert.getValueInteger("reopenCount");
            Instant start   = alert.getValueInstant("firstRaisedAt");
            if((reopens != null && reopens > 0) || (start != null && !start.plus(step.getValueInteger("afterMinutes"), ChronoUnit.MINUTES).isAfter(now)))
            {
               return (true);
            }
         }
      }
      return (reminderIsDue(alert, type, now));
   }



   /*******************************************************************************
    ** One alert is an atomic unit, including in-app recipients and delivery rows.
    *******************************************************************************/
   private int process(Integer alertId) throws QException
   {
      QBackendTransaction previous = QContext.getQBackendTransaction();
      try(QBackendTransaction transaction = QBackendTransaction.openFor(new QueryInput(AlertsAlert.TABLE_NAME)))
      {
         QContext.setTransaction(transaction);
         try
         {
            int changed = apply(AlertsDb.byId(AlertsAlert.TABLE_NAME, alertId), runtime.now());
            transaction.commit();
            return (changed);
         }
         catch(Exception e)
         {
            transaction.rollback();
            throw (new QException("Could not apply timed notifications for alert " + alertId, e));
         }
      }
      finally
      {
         QContext.setTransaction(previous);
      }
   }



   /*******************************************************************************
    ** Acknowledge, snooze, resolve, either mute effect, and disabled types stop work.
    *******************************************************************************/
   private int apply(QRecord alert, Instant now) throws QException
   {
      if(alert == null || !Status.OPEN.name().equals(alert.getValueString("status")) || alert.getValue("acknowledgedAt") != null)
      {
         return (0);
      }
      Instant checked = alert.getValueInstant("timedNotificationCheckedAt");
      if(checked != null && !checked.truncatedTo(ChronoUnit.MINUTES).isBefore(now.truncatedTo(ChronoUnit.MINUTES)))
      {
         return (0);
      }
      QRecord type = runtime.getReference().type(alert.getValue("alertTypeId"));
      if(type == null || !canNotify(type))
      {
         return (0);
      }
      AlertsEngine.AlertTarget target = AlertsEngine.AlertTarget.of(alert);
      if(Boolean.TRUE.equals(alert.getValueBoolean("muted")) || Boolean.TRUE.equals(alert.getValueBoolean("flapping"))
         || runtime.getRouter().isMuted(target, now, MuteEffect.SILENCE_NOTIFICATIONS)
         || runtime.getRouter().isSuppressedByMaintenance(target, now))
      {
         return (0);
      }

      int changed = escalate(alert, type, now) ? 1 : 0;
      QRecord fresh = AlertsDb.byId(AlertsAlert.TABLE_NAME, alert.getValue("id"));
      if(reminderIsDue(fresh, type, now))
      {
         if(runtime.getRouter().remind(fresh) > 0)
         {
            changed = 1;
         }
      }
      AlertsDb.update(AlertsAlert.TABLE_NAME, new QRecord().withValue("id", alert.getValue("id")).withValue("timedNotificationCheckedAt", now));
      return (changed);
   }



   /*******************************************************************************
    ** Type policy wins; otherwise use the alert's group policy. Steps are ordered
    ** by stepOrder and measured from the most recent reopen (else first raise).
    ** At most one step is taken per minute; missed steps are not burst-delivered.
    *******************************************************************************/
   private boolean escalate(QRecord alert, QRecord type, Instant now) throws QException
   {
      Serializable policyId = policyId(alert, type);
      QRecord      policy   = runtime.getReference().policy(policyId);
      if(policy == null || !Boolean.TRUE.equals(policy.getValueBoolean("enabled")))
      {
         return (false);
      }
      QRecord reopened = AlertsDb.first(AlertsEvent.TABLE_NAME, AlertsDb.eq("alertId", alert.getValue("id"))
         .withCriteria("eventType", QCriteriaOperator.EQUALS, EventType.REOPENED.name()).withOrderBy(new QFilterOrderBy("id", false)));
      Instant start = reopened == null ? alert.getValueInstant("firstRaisedAt") : reopened.getValueInstant("at");
      int level = alert.getValueInteger("escalationLevel") == null ? 0 : alert.getValueInteger("escalationLevel");
      QRecord step = nextStep(policyId, level);
      if(step == null)
      {
         step = repeatStep(alert, policy, reopened, level, now);
      }
      if(step == null || start == null || !stepIsUsable(step) || start.plus(step.getValueInteger("afterMinutes"), ChronoUnit.MINUTES).isAfter(now))
      {
         return (false);
      }
      int nextLevel = step.getValueInteger("stepOrder");
      Integer eventId = runtime.getEngine().event(alert.getValueInteger("id"), EventType.ESCALATED, null,
         String.valueOf(level), String.valueOf(nextLevel), level == nextLevel ? "Repeated final escalation step" : "Escalation step " + nextLevel, now);
      runtime.getRouter().escalate(alert, step, eventId);
      AlertsDb.update(AlertsAlert.TABLE_NAME, new QRecord().withValue("id", alert.getValue("id")).withValue("escalationLevel", nextLevel));
      return (true);
   }



   /*******************************************************************************
    ** Repeat only the final step, capped by the number of same-level events in
    ** this open cycle. Repeat spacing uses escalation time, never reminder time.
    *******************************************************************************/
   private QRecord repeatStep(QRecord alert, QRecord policy, QRecord reopened, int level, Instant now) throws QException
   {
      Integer interval = policy.getValueInteger("repeatAfterMinutes");
      Integer maxRepeats = policy.getValueInteger("maxRepeats");
      if(level == 0 || interval == null || interval <= 0 || maxRepeats == null || maxRepeats <= 0)
      {
         return (null);
      }
      QQueryFilter cycle = AlertsDb.eq("alertId", alert.getValue("id"))
         .withCriteria("eventType", QCriteriaOperator.EQUALS, EventType.ESCALATED.name())
         .withCriteria("id", QCriteriaOperator.GREATER_THAN, reopened == null ? 0 : reopened.getValueInteger("id"));
      QRecord last = AlertsDb.first(AlertsEvent.TABLE_NAME, cycle.withOrderBy(new QFilterOrderBy("id", false)));
      if(last == null || last.getValueInstant("at").plus(interval, ChronoUnit.MINUTES).isAfter(now))
      {
         return (null);
      }
      int repeats = AlertsDb.count(AlertsEvent.TABLE_NAME, AlertsDb.eq("alertId", alert.getValue("id"))
         .withCriteria("eventType", QCriteriaOperator.EQUALS, EventType.ESCALATED.name())
         .withCriteria("id", QCriteriaOperator.GREATER_THAN, reopened == null ? 0 : reopened.getValueInteger("id"))
         .withCriteria("fromValue", QCriteriaOperator.EQUALS, String.valueOf(level))
         .withCriteria("toValue", QCriteriaOperator.EQUALS, String.valueOf(level)));
      if(repeats >= maxRepeats)
      {
         return (null);
      }
      for(QRecord step : runtime.getReference().steps(policy.getValue("id")))
      {
         if(step.getValueInteger("stepOrder") != null && step.getValueInteger("stepOrder") == level)
         {
            return (step);
         }
      }
      return (null);
   }



   /*******************************************************************************
    ** The policy that applies: the type's, else the alert's group's (null: none).
    *******************************************************************************/
   private Serializable policyId(QRecord alert, QRecord type) throws QException
   {
      Integer policyId = type.getValueInteger("escalationPolicyId");
      if(policyId == null)
      {
         QRecord group = runtime.getReference().group(alert.getValue("groupId"));
         policyId = group == null ? null : group.getValueInteger("escalationPolicyId");
      }
      return (policyId);
   }



   /*******************************************************************************
    ** The policy's first step after a level (null: none).
    *******************************************************************************/
   private QRecord nextStep(Serializable policyId, int level) throws QException
   {
      for(QRecord step : runtime.getReference().steps(policyId))
      {
         if(step.getValueInteger("stepOrder") != null && step.getValueInteger("stepOrder") > level)
         {
            return (step);
         }
      }
      return (null);
   }



   /*******************************************************************************
    ** Whether a step can ever be taken: a delay, and only for OPEN alerts.
    *******************************************************************************/
   private static boolean stepIsUsable(QRecord step)
   {
      return (step.getValueInteger("afterMinutes") != null && step.getValueInteger("afterMinutes") >= 0 && Status.OPEN.name().equals(step.getValueString("onlyIfStatus")));
   }



   /*******************************************************************************
    ** Whether the type's alerts notify at all.
    *******************************************************************************/
   private static boolean canNotify(QRecord type)
   {
      return (!Boolean.FALSE.equals(type.getValueBoolean("enabled")) && !Boolean.FALSE.equals(type.getValueBoolean("notify")));
   }



   /*******************************************************************************
    ** Whether the reminder interval (the type's; hourly for CRITICAL when the
    ** type has none) has passed since the last raise or notification.
    *******************************************************************************/
   private static boolean reminderIsDue(QRecord alert, QRecord type, Instant now)
   {
      Integer interval = type.getValueInteger("reminderIntervalMinutes");
      if(interval == null && "CRITICAL".equals(alert.getValueString("severity")))
      {
         interval = DEFAULT_CRITICAL_REMINDER_MINUTES;
      }
      Instant raised = latest(alert.getValueInstant("lastRaisedAt"), alert.getValueInstant("firstRaisedAt"));
      Instant since  = latest(alert.getValueInstant("lastNotifiedAt"), raised);
      return (interval != null && interval > 0 && since != null && !since.plus(interval, ChronoUnit.MINUTES).isAfter(now));
   }



   /*******************************************************************************
    ** Later of two optional timestamps.
    *******************************************************************************/
   private static Instant latest(Instant left, Instant right)
   {
      return (left == null ? right : right == null || left.isAfter(right) ? left : right);
   }
}
