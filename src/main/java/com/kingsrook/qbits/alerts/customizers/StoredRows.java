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

package com.kingsrook.qbits.alerts.customizers;


import java.io.Serializable;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.model.metadata.fields.QFieldMetaData;
import com.kingsrook.qqq.backend.core.model.metadata.tables.QTableMetaData;
import com.kingsrook.qqq.backend.core.model.statusmessages.BadInputStatusMessage;
import com.kingsrook.qqq.backend.core.model.statusmessages.NotFoundStatusMessage;
import com.kingsrook.qqq.backend.core.utils.CollectionUtils;
import com.kingsrook.qqq.backend.core.utils.StringUtils;
import com.kingsrook.qqq.backend.core.utils.ValueUtils;


/*******************************************************************************
 ** The one way this qbit's customizers pair a record being saved with the row
 ** that is stored, and read from a save the values a rule is decided on.
 **
 ** - A record and its stored row are paired on the primary key as the field's
 **   type reads it, so the key means the same row here as it does to the
 **   backend, however a route wrote it.
 ** - A record that has no stored row is refused: a rule that is decided from
 **   the stored row is never decided without one. That covers a key that
 **   cannot be read as the field's type, and an update for which QQQ handed
 **   over no stored rows at all.
 ** - A rule is decided on the row as the save would leave it: the stored row
 **   with the save's values over it.
 ** - A value a rule is decided on is read as the field's type and written
 **   back in that type, so what is stored is what was judged; a choice field
 **   takes one of its declared values, exactly.
 *******************************************************************************/
final class StoredRows
{
   static final String NO_STORED_ROW_MESSAGE = "No stored record was found for this save.";

   private final QTableMetaData             table;
   private final Map<Serializable, QRecord> byKey = new HashMap<>();



   /*******************************************************************************
    **
    *******************************************************************************/
   private StoredRows(QTableMetaData table)
   {
      this.table = table;
   }



   /*******************************************************************************
    ** The stored rows QQQ fetched for an update, by typed primary key.
    *******************************************************************************/
   static StoredRows of(QTableMetaData table, Optional<List<QRecord>> oldRecordList)
   {
      StoredRows rows = new StoredRows(table);
      for(QRecord stored : oldRecordList.orElse(List.of()))
      {
         Serializable key = rows.key(stored);
         if(key != null)
         {
            rows.byKey.put(key, stored);
         }
      }
      return (rows);
   }



   /*******************************************************************************
    ** The stored row of a record, or null: then the record is refused (it
    ** gets an error, unless QQQ already gave it one).
    *******************************************************************************/
   QRecord pair(QRecord record)
   {
      Serializable key    = key(record);
      QRecord      stored = key == null ? null : byKey.get(key);
      if(stored == null && CollectionUtils.nullSafeIsEmpty(record.getErrors()))
      {
         record.addError(new NotFoundStatusMessage(NO_STORED_ROW_MESSAGE));
      }
      return (stored);
   }



   /*******************************************************************************
    ** A record's primary key as the field's type reads it; null when it has
    ** none or it cannot be read as that type.
    *******************************************************************************/
   private Serializable key(QRecord record)
   {
      try
      {
         QFieldMetaData field = table.getField(table.getPrimaryKeyField());
         return (ValueUtils.getValueAsFieldType(field.getType(), record.getValue(field.getName())));
      }
      catch(RuntimeException e)
      {
         return (null);
      }
   }



   /*******************************************************************************
    ** The row as the save would leave it: the stored row with the save's
    ** values over it. Its errors are its own.
    *******************************************************************************/
   static QRecord asSaved(QRecord stored, QRecord record)
   {
      QRecord saved = new QRecord();
      stored.getValues().forEach(saved::setValue);
      record.getValues().forEach(saved::setValue);
      return (saved);
   }



   /*******************************************************************************
    ** Read a yes/no value a rule is decided on, and write it back as that
    ** boolean, so the value stored is the value judged whatever type the save
    ** sent: text as QQQ reads it (true and yes, in any case), a number as a
    ** database takes it (anything but zero). Null when the record has no
    ** value for the field.
    *******************************************************************************/
   static Boolean judgedBoolean(QRecord record, String fieldName)
   {
      Serializable value = record.getValue(fieldName);
      if(value == null || (value instanceof String string && !StringUtils.hasContent(string)))
      {
         return (null);
      }
      Boolean judged = value instanceof Number number ? Boolean.valueOf(number.doubleValue() != 0) : ValueUtils.getValueAsBoolean(value);
      record.setValue(fieldName, judged);
      return (judged);
   }



   /*******************************************************************************
    ** A choice field a rule is decided on takes one of its declared values,
    ** exactly: a value in another case or with a space around it is not that
    ** value to the rule, so it is not stored either. No value is not checked
    ** here. False (and an error on the record) when the value is not one.
    *******************************************************************************/
   static boolean requireDeclaredValue(QRecord record, QTableMetaData table, String fieldName, Enum<?>[] declared)
   {
      Serializable value = record.getValue(fieldName);
      if(value == null || (value instanceof String string && string.isEmpty()))
      {
         return (true);
      }
      List<String> names = Arrays.stream(declared).map(Enum::name).toList();
      if(value instanceof String && names.contains(value))
      {
         return (true);
      }
      record.addError(new BadInputStatusMessage(table.getField(fieldName).getLabel() + " must be one of: " + String.join(", ", names) + "."));
      return (false);
   }
}
