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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import com.kingsrook.qbits.alerts.AlertsRuntime;
import com.kingsrook.qbits.alerts.model.AlertsEscalationPolicy;
import com.kingsrook.qbits.alerts.model.AlertsEscalationStep;
import com.kingsrook.qbits.alerts.model.AlertsGroup;
import com.kingsrook.qbits.alerts.model.AlertsMute;
import com.kingsrook.qbits.alerts.model.AlertsPossibleValues.MuteEffect;
import com.kingsrook.qbits.alerts.model.AlertsType;
import com.kingsrook.qqq.backend.core.cluster.ClusterCaches;
import com.kingsrook.qqq.backend.core.exceptions.QException;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QCriteriaOperator;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QFilterOrderBy;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QQueryFilter;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.utils.ValueUtils;
import com.kingsrook.qqq.backend.core.utils.memoization.Memoization;


/*******************************************************************************
 ** The slow-changing rows the engine reads on every signal and every job tick:
 ** alert types, groups, escalation policies with their steps, and enabled
 ** mutes. Each table is held whole (they are small: a row per declared
 ** type, group or policy), so a tick or a raise reads them from memory.
 **
 ** Mechanism: core Memoization registered with core ClusterCaches.
 ** - Invalidation: every insert, update and delete of these tables through QQQ
 **   (AlertsReferenceCacheListener, an instance record-change listener) clears
 **   that table here and, through the ClusterBus, on every other node.
 **   Updates of the engine's own counters on alerts_type (openCount,
 **   lastRaisedAt) do not clear it; cached type rows do not carry those fields.
 ** - Safety net: an entry lives for TTL (a lost cluster event, a write that did
 **   not go through QQQ, or a listener that ran before its transaction
 **   committed is corrected within it).
 ** - Bound: a table with more than MAX_ROWS rows is not held; its lookups query
 **   the database, as they did before this cache.
 ** - Failure: a failed load is not cached and throws to the caller, as the
 **   query it replaces did.
 **
 ** Rows handed out are shared: callers must not change them (single-row
 ** lookups return a copy).
 *******************************************************************************/
public class AlertsReferenceCache
{
   public static final String CACHE_NAME = "alerts.reference";

   public static final Set<String> TABLES = Set.of(AlertsType.TABLE_NAME, AlertsGroup.TABLE_NAME, AlertsEscalationPolicy.TABLE_NAME, AlertsEscalationStep.TABLE_NAME, AlertsMute.TABLE_NAME);

   /** the engine's own counters on alerts_type: written on every raise, never read from the cache. */
   public static final Set<String> TYPE_COUNTER_FIELDS = Set.of("openCount", "lastRaisedAt");

   static final Duration TTL      = Duration.ofSeconds(60);
   static final int      MAX_ROWS = 2_000;

   private static final Set<AlertsReferenceCache> LIVE = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

   static
   {
      ClusterCaches.shared(CACHE_NAME, LIVE, () -> clearLocal(null), AlertsReferenceCache::clearLocal);
   }

   private final AlertsRuntime                 runtime;
   private final Memoization<String, Snapshot> tables = new Memoization<>(TTL, TABLES.size());



   /*******************************************************************************
    ** One table's rows as they were read.
    **
    ** @param rows the rows (null: the table is too large to hold)
    ** @param byId the rows by primary key
    *******************************************************************************/
   private record Snapshot(List<QRecord> rows, Map<Integer, QRecord> byId)
   {
   }



   /*******************************************************************************
    ** Constructor
    *******************************************************************************/
   public AlertsReferenceCache(AlertsRuntime runtime)
   {
      this.runtime = runtime;
      LIVE.add(this);
   }



   /*******************************************************************************
    ** A table changed: clear it on this node and on every other node.
    *******************************************************************************/
   public static void invalidate(String tableName)
   {
      ClusterCaches.invalidateKey(CACHE_NAME, tableName);
   }



   /*******************************************************************************
    ** Clear one table (null: all) in every cache of this JVM.
    *******************************************************************************/
   static void clearLocal(String tableName)
   {
      List<AlertsReferenceCache> caches;
      synchronized(LIVE)
      {
         caches = new ArrayList<>(LIVE);
      }
      for(AlertsReferenceCache cache : caches)
      {
         if(tableName == null)
         {
            cache.tables.clear();
         }
         else
         {
            cache.tables.clearKey(tableName);
         }
      }
   }



   /*******************************************************************************
    ** The alert type with this id, or null.
    *******************************************************************************/
   public QRecord type(Serializable id) throws QException
   {
      return (byId(AlertsType.TABLE_NAME, id));
   }



   /*******************************************************************************
    ** The alert type with this name, or null.
    *******************************************************************************/
   public QRecord typeByName(String name) throws QException
   {
      List<QRecord> rows = rows(AlertsType.TABLE_NAME);
      if(rows == null)
      {
         return (withoutCounters(AlertsDb.first(AlertsType.TABLE_NAME, AlertsDb.eq("name", name))));
      }
      for(QRecord row : rows)
      {
         if(name != null && name.equals(row.getValueString("name")))
         {
            return (new QRecord(row));
         }
      }
      return (null);
   }



   /*******************************************************************************
    ** Every alert type (shared rows: read only), or null when there are too
    ** many to hold.
    *******************************************************************************/
   public List<QRecord> types() throws QException
   {
      return (rows(AlertsType.TABLE_NAME));
   }



   /*******************************************************************************
    ** The group with this id, or null.
    *******************************************************************************/
   public QRecord group(Serializable id) throws QException
   {
      return (byId(AlertsGroup.TABLE_NAME, id));
   }



   /*******************************************************************************
    ** Every group (shared rows: read only), or null when there are too many.
    *******************************************************************************/
   public List<QRecord> groups() throws QException
   {
      return (rows(AlertsGroup.TABLE_NAME));
   }



   /*******************************************************************************
    ** The escalation policy with this id, or null.
    *******************************************************************************/
   public QRecord policy(Serializable id) throws QException
   {
      return (byId(AlertsEscalationPolicy.TABLE_NAME, id));
   }



   /*******************************************************************************
    ** Every escalation policy (shared rows: read only), or null when there are
    ** too many.
    *******************************************************************************/
   public List<QRecord> policies() throws QException
   {
      return (rows(AlertsEscalationPolicy.TABLE_NAME));
   }



   /*******************************************************************************
    ** A policy's steps by stepOrder (shared rows: read only).
    *******************************************************************************/
   public List<QRecord> steps(Serializable policyId) throws QException
   {
      Integer id = ValueUtils.getValueAsInteger(policyId);
      if(id == null)
      {
         return (List.of());
      }
      List<QRecord> rows = rows(AlertsEscalationStep.TABLE_NAME);
      if(rows == null)
      {
         return (AlertsDb.query(AlertsEscalationStep.TABLE_NAME, AlertsDb.eq("policyId", id).withOrderBy(new QFilterOrderBy("stepOrder", true)).withOrderBy(new QFilterOrderBy("id", true))));
      }
      List<QRecord> steps = new ArrayList<>();
      for(QRecord row : rows)
      {
         if(id.equals(row.getValueInteger("policyId")))
         {
            steps.add(row);
         }
      }
      return (steps);
   }



   /*******************************************************************************
    ** Enabled mutes with this effect that are active now (shared rows: read
    ** only).
    *******************************************************************************/
   public List<QRecord> activeMutes(Instant now, MuteEffect effect) throws QException
   {
      List<QRecord> rows = rows(AlertsMute.TABLE_NAME);
      if(rows == null)
      {
         return (AlertsDb.query(AlertsMute.TABLE_NAME, AlertsDb.eq("enabled", true)
            .withCriteria("effect", QCriteriaOperator.EQUALS, effect.name())
            .withCriteria("startsAt", QCriteriaOperator.LESS_THAN_OR_EQUALS, now)
            .withCriteria("endsAt", QCriteriaOperator.GREATER_THAN, now)));
      }
      List<QRecord> active = new ArrayList<>();
      for(QRecord row : rows)
      {
         Instant startsAt = row.getValueInstant("startsAt");
         Instant endsAt   = row.getValueInstant("endsAt");
         if(effect.name().equals(row.getValueString("effect")) && startsAt != null && !startsAt.isAfter(now) && endsAt != null && endsAt.isAfter(now))
         {
            active.add(row);
         }
      }
      return (active);
   }



   /*******************************************************************************
    ** A row by primary key, from memory or (for a table too large to hold) the
    ** database. A copy: the caller may change it.
    *******************************************************************************/
   private QRecord byId(String tableName, Serializable id) throws QException
   {
      Integer key = ValueUtils.getValueAsInteger(id);
      if(key == null)
      {
         return (null);
      }
      Snapshot snapshot = snapshot(tableName);
      if(snapshot.rows() == null)
      {
         QRecord row = AlertsDb.byId(tableName, key);
         return (AlertsType.TABLE_NAME.equals(tableName) ? withoutCounters(row) : row);
      }
      QRecord row = snapshot.byId().get(key);
      return (row == null ? null : new QRecord(row));
   }



   /*******************************************************************************
    ** A table's rows, or null when it is too large to hold.
    *******************************************************************************/
   private List<QRecord> rows(String tableName) throws QException
   {
      return (snapshot(tableName).rows());
   }



   /*******************************************************************************
    ** The table as held, read (as the system, which is outside any caller's
    ** transaction) when it is not held or its entry expired.
    *******************************************************************************/
   private Snapshot snapshot(String tableName) throws QException
   {
      return (tables.getResultThrowing(tableName, name -> runtime.asSystem(() -> load(name))).orElseThrow());
   }



   /*******************************************************************************
    ** Read a table (of mutes, the enabled ones).
    *******************************************************************************/
   private Snapshot load(String tableName) throws QException
   {
      QQueryFilter filter = new QQueryFilter().withOrderBy(new QFilterOrderBy("id", true)).withLimit(MAX_ROWS + 1);
      if(AlertsMute.TABLE_NAME.equals(tableName))
      {
         filter.withCriteria("enabled", QCriteriaOperator.EQUALS, true);
      }
      List<QRecord> rows = AlertsDb.query(tableName, filter);
      if(rows.size() > MAX_ROWS)
      {
         return (new Snapshot(null, Map.of()));
      }
      if(AlertsEscalationStep.TABLE_NAME.equals(tableName))
      {
         rows = new ArrayList<>(rows);
         rows.sort(Comparator.comparing((QRecord row) -> row.getValueInteger("stepOrder"), Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(row -> row.getValueInteger("id")));
      }
      Map<Integer, QRecord> byId = new HashMap<>();
      for(QRecord row : rows)
      {
         if(AlertsType.TABLE_NAME.equals(tableName))
         {
            withoutCounters(row);
         }
         byId.put(row.getValueInteger("id"), row);
      }
      return (new Snapshot(List.copyOf(rows), Map.copyOf(byId)));
   }



   /*******************************************************************************
    ** A type row without the engine's counters, which this cache does not keep
    ** current (null safe).
    *******************************************************************************/
   private static QRecord withoutCounters(QRecord type)
   {
      if(type != null)
      {
         TYPE_COUNTER_FIELDS.forEach(type::removeValue);
      }
      return (type);
   }
}
