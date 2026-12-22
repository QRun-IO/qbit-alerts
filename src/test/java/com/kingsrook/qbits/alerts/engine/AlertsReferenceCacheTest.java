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


import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import com.kingsrook.qbits.alerts.BaseAlertsTest;
import com.kingsrook.qbits.alerts.StatementCounter;
import com.kingsrook.qbits.alerts.model.AlertsGroup;
import com.kingsrook.qbits.alerts.model.AlertsMute;
import com.kingsrook.qbits.alerts.model.AlertsType;
import com.kingsrook.qqq.backend.core.alerts.AlertSeverity;
import com.kingsrook.qqq.backend.core.alerts.AlertSignal;
import com.kingsrook.qqq.backend.core.alerts.AlertsInstanceMetaData;
import com.kingsrook.qqq.backend.core.alerts.QAlertTypeMetaData;
import com.kingsrook.qqq.backend.core.cluster.ClusterCaches;
import com.kingsrook.qqq.backend.core.exceptions.QException;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.model.metadata.QInstance;
import com.kingsrook.qqq.backend.core.model.metadata.code.QCodeReference;
import com.kingsrook.qqq.backend.module.rdbms.jdbc.ConnectionManager;
import com.kingsrook.qqq.backend.module.rdbms.model.metadata.RDBMSBackendMetaData;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;


/*******************************************************************************
 ** AlertsReferenceCache: what is held, what clears it (a write through QQQ, a
 ** cluster event), what does not (the engine's own type counters), and what
 ** happens to a table too large to hold.
 *******************************************************************************/
class AlertsReferenceCacheTest extends BaseAlertsTest
{
   private static final String TYPE = "test.cached";



   /*******************************************************************************
    ** One declared type; every statement is recorded.
    *******************************************************************************/
   @Override
   protected void customizeInstance(QInstance instance)
   {
      AlertsInstanceMetaData.ofOrWithNew(instance).withAlertType(new QAlertTypeMetaData()
         .withName(TYPE).withLabel("Cached alert").withGroupName("cached").withDefaultSeverity(AlertSeverity.ERROR));
      ((RDBMSBackendMetaData) instance.getBackend(BACKEND_NAME)).setActionStrategyCodeReference(new QCodeReference(StatementCounter.class));
   }



   /*******************************************************************************
    ** Change rows behind QQQ's back (no record-change event).
    *******************************************************************************/
   private void sql(String sql) throws Exception
   {
      try(Connection connection = ConnectionManager.getConnection((RDBMSBackendMetaData) qInstance.getBackend(BACKEND_NAME)); Statement statement = connection.createStatement())
      {
         statement.execute(sql);
      }
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   private void update(String table, QRecord record) throws QException
   {
      runtime.asSystem(() -> AlertsDb.update(table, record));
   }



   /*******************************************************************************
    ** An admin's change to a type, a group or a mute (any write through QQQ) is
    ** seen by the next signal.
    *******************************************************************************/
   @Test
   void testWritesThroughQqqAreSeenAtOnce() throws Exception
   {
      QRecord alert = runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("one"));
      assertThat(alert).isNotNull();

      update(AlertsType.TABLE_NAME, new QRecord().withValue("id", alert.getValue("alertTypeId")).withValue("enabled", false));
      assertThat(runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("two"))).isNull();

      update(AlertsType.TABLE_NAME, new QRecord().withValue("id", alert.getValue("alertTypeId")).withValue("enabled", true));
      assertThat(runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("two"))).isNotNull();

      QRecord mute = runtime.asSystem(() -> AlertsDb.insert(AlertsMute.TABLE_NAME, new QRecord().withValue("name", "Window").withValue("scopeType", "ALERT_TYPE").withValue("scopeValue", TYPE)
         .withValue("enabled", true).withValue("effect", "SUPPRESS_ALERTS").withValue("startsAt", clock.instant()).withValue("endsAt", clock.instant().plusSeconds(3600))));
      assertThat(runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("three"))).isNull();

      update(AlertsMute.TABLE_NAME, new QRecord().withValue("id", mute.getValue("id")).withValue("enabled", false));
      assertThat(runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("three"))).isNotNull();

      update(AlertsGroup.TABLE_NAME, new QRecord().withValue("id", alert.getValue("groupId")).withValue("label", "Renamed"));
      assertThat(runtime.getReference().group(alert.getValue("groupId")).getValueString("label")).isEqualTo("Renamed");
   }



   /*******************************************************************************
    ** A raise updates its type's open count and last-raised time; that does not
    ** clear the held types (it would on every raise), and held type rows do not
    ** carry those counters.
    *******************************************************************************/
   @Test
   void testTypeCountersDoNotClear() throws Exception
   {
      QRecord alert = runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("same"));
      runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("same"));
      StatementCounter.reset();
      runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("same"));
      runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("other"));
      assertThat(StatementCounter.statements()).noneMatch(sql -> sql.contains("FROM `alerts_type`") && !sql.contains("WHERE"));

      QRecord stored = runtime.asSystem(() -> AlertsDb.byId(AlertsType.TABLE_NAME, alert.getValue("alertTypeId")));
      assertThat(stored.getValueInteger("openCount")).isEqualTo(2);
      assertThat(stored.getValueInstant("lastRaisedAt")).isEqualTo(clock.instant());
      QRecord held = runtime.getReference().type(alert.getValue("alertTypeId"));
      assertThat(held.getValueString("name")).isEqualTo(TYPE);
      assertThat(held.getValues()).doesNotContainKeys("openCount", "lastRaisedAt");
   }



   /*******************************************************************************
    ** A change that did not go through QQQ on this node (another node's write)
    ** is held until the cluster event for that table arrives, or the entry
    ** expires. A lookup returns a copy, so a caller cannot change what is held.
    *******************************************************************************/
   @Test
   void testClusterEventClearsTheTable() throws Exception
   {
      runtime.getTypeSync().syncIfNeeded();
      QRecord type = runtime.getReference().typeByName(TYPE);
      assertThat(type.getValueString("label")).isEqualTo("Cached alert");
      type.setValue("label", "Changed by a caller");
      assertThat(runtime.getReference().typeByName(TYPE).getValueString("label")).isEqualTo("Cached alert");

      sql("UPDATE alerts_type SET label = 'Changed elsewhere' WHERE name = '" + TYPE + "'");
      assertThat(runtime.getReference().typeByName(TYPE).getValueString("label")).isEqualTo("Cached alert");

      ClusterCaches.invalidateKey(AlertsReferenceCache.CACHE_NAME, AlertsGroup.TABLE_NAME);
      assertThat(runtime.getReference().typeByName(TYPE).getValueString("label")).isEqualTo("Cached alert");

      ClusterCaches.invalidateKey(AlertsReferenceCache.CACHE_NAME, AlertsType.TABLE_NAME);
      assertThat(runtime.getReference().typeByName(TYPE).getValueString("label")).isEqualTo("Changed elsewhere");

      sql("UPDATE alerts_type SET label = 'Changed again' WHERE name = '" + TYPE + "'");
      ClusterCaches.invalidate(AlertsReferenceCache.CACHE_NAME);
      assertThat(runtime.getReference().typeByName(TYPE).getValueString("label")).isEqualTo("Changed again");
   }



   /*******************************************************************************
    ** A table with more rows than the cache holds is read from the database on
    ** each lookup, as before the cache; the engine works the same.
    *******************************************************************************/
   @Test
   void testTableTooLargeIsNotHeld() throws Exception
   {
      QRecord alert = runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("one"));
      try(Connection connection = ConnectionManager.getConnection((RDBMSBackendMetaData) qInstance.getBackend(BACKEND_NAME));
         PreparedStatement insert = connection.prepareStatement("INSERT INTO alerts_group (name, label) VALUES (?, ?)"))
      {
         for(int i = 0; i <= AlertsReferenceCache.MAX_ROWS; i++)
         {
            insert.setString(1, "bulk-" + i);
            insert.setString(2, "Bulk " + i);
            insert.addBatch();
         }
         insert.executeBatch();
      }
      ClusterCaches.invalidateKey(AlertsReferenceCache.CACHE_NAME, AlertsGroup.TABLE_NAME);

      assertThat(runtime.getReference().groups()).isNull();
      assertThat(runtime.getReference().group(alert.getValue("groupId")).getValueString("name")).isEqualTo("cached");
      sql("UPDATE alerts_group SET label = 'Read each time' WHERE name = 'cached'");
      assertThat(runtime.getReference().group(alert.getValue("groupId")).getValueString("label")).isEqualTo("Read each time");
      assertThat(runtime.getReference().group(-1)).isNull();
      assertThat(new EscalationAndReminder(runtime).runDue()).isZero();
      assertThat(runtime.getEngine().raise(new AlertSignal(TYPE).withDedupKey("two"))).isNotNull();
   }
}
