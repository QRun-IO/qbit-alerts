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


import java.util.Set;
import com.kingsrook.qbits.alerts.model.AlertsType;
import com.kingsrook.qqq.backend.core.actions.tables.listeners.RecordChangeEvent;
import com.kingsrook.qqq.backend.core.actions.tables.listeners.RecordChangeListenerInterface;
import com.kingsrook.qqq.backend.core.actions.tables.listeners.RecordChangeType;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.utils.CollectionUtils;


/*******************************************************************************
 ** Clears AlertsReferenceCache when one of its tables is written through QQQ
 ** (the engine, a screen, an import or the API), on this node and, through the
 ** ClusterBus, on the others. The engine's own counter updates on alerts_type
 ** are ignored: they happen on every raise and the cache does not hold them.
 *******************************************************************************/
public class AlertsReferenceCacheListener implements RecordChangeListenerInterface
{
   private static final Set<String> NOT_CONFIGURATION = Set.of("id", "modifyDate");



   /*******************************************************************************
    **
    *******************************************************************************/
   @Override
   public boolean appliesTo(String tableName, RecordChangeType type)
   {
      return (AlertsReferenceCache.TABLES.contains(tableName));
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   @Override
   public void onRecordsChanged(RecordChangeEvent event)
   {
      if(event.getType() == RecordChangeType.UPDATE && AlertsType.TABLE_NAME.equals(event.getTableName()) && onlyCounters(event))
      {
         return;
      }
      AlertsReferenceCache.invalidate(event.getTableName());
   }



   /*******************************************************************************
    ** Whether every updated type row carries nothing but the engine's counters.
    *******************************************************************************/
   private static boolean onlyCounters(RecordChangeEvent event)
   {
      if(CollectionUtils.nullSafeIsEmpty(event.getRecords()))
      {
         return (false);
      }
      for(QRecord record : event.getRecords())
      {
         for(String field : record.getValues().keySet())
         {
            if(!AlertsReferenceCache.TYPE_COUNTER_FIELDS.contains(field) && !NOT_CONFIGURATION.contains(field))
            {
               return (false);
            }
         }
      }
      return (true);
   }
}
