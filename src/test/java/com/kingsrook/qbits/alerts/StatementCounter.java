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


import java.io.Serializable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.kingsrook.qqq.backend.core.exceptions.QException;
import com.kingsrook.qqq.backend.core.model.metadata.fields.QFieldMetaData;
import com.kingsrook.qqq.backend.module.rdbms.strategy.BaseRDBMSActionStrategy;


/*******************************************************************************
 ** The standard RDBMS action strategy, recording every statement it sends to
 ** the database, so a test can state how many statements a job or a request
 ** issues. Statements are what a host pays for: each one is a round trip and a
 ** connection check-out.
 *******************************************************************************/
public class StatementCounter extends BaseRDBMSActionStrategy
{
   private static final List<String> STATEMENTS = Collections.synchronizedList(new ArrayList<>());

   private static final Pattern TABLE = Pattern.compile("(?i)\\b(?:FROM|INTO|UPDATE)\\s+[`\"]?([a-z_]+)");



   /*******************************************************************************
    ** Forget what was recorded.
    *******************************************************************************/
   public static void reset()
   {
      STATEMENTS.clear();
   }



   /*******************************************************************************
    ** How many statements ran since the last reset.
    *******************************************************************************/
   public static int count()
   {
      return (STATEMENTS.size());
   }



   /*******************************************************************************
    ** How many statements ran against one table since the last reset.
    *******************************************************************************/
   public static int count(String tableName)
   {
      return (byTable().getOrDefault(tableName, 0));
   }



   /*******************************************************************************
    ** Statements by the first table each names.
    *******************************************************************************/
   public static Map<String, Integer> byTable()
   {
      Map<String, Integer> counts = new TreeMap<>();
      synchronized(STATEMENTS)
      {
         for(String sql : STATEMENTS)
         {
            Matcher matcher = TABLE.matcher(sql);
            counts.merge(matcher.find() ? matcher.group(1) : "?", 1, Integer::sum);
         }
      }
      return (counts);
   }



   /*******************************************************************************
    ** The recorded statements, in order.
    *******************************************************************************/
   public static List<String> statements()
   {
      synchronized(STATEMENTS)
      {
         return (new ArrayList<>(STATEMENTS));
      }
   }



   /***************************************************************************
    **
    ***************************************************************************/
   @Override
   public PreparedStatement executeUpdate(Connection connection, String sql, List<Object> params) throws SQLException
   {
      STATEMENTS.add(sql);
      return (super.executeUpdate(connection, sql, params));
   }



   /***************************************************************************
    **
    ***************************************************************************/
   @Override
   public void executeBatchUpdate(Connection connection, String updateSQL, List<List<Serializable>> values) throws SQLException
   {
      STATEMENTS.add(updateSQL);
      super.executeBatchUpdate(connection, updateSQL, values);
   }



   /***************************************************************************
    **
    ***************************************************************************/
   @Override
   public List<Serializable> executeInsertForGeneratedIds(Connection connection, String sql, List<Object> params, QFieldMetaData primaryKeyField) throws SQLException
   {
      STATEMENTS.add(sql);
      return (super.executeInsertForGeneratedIds(connection, sql, params, primaryKeyField));
   }



   /***************************************************************************
    **
    ***************************************************************************/
   @Override
   public Integer executeUpdateForRowCount(Connection connection, String sql, Object... params) throws SQLException
   {
      STATEMENTS.add(sql);
      return (super.executeUpdateForRowCount(connection, sql, params));
   }



   /***************************************************************************
    **
    ***************************************************************************/
   @Override
   public void executeStatement(PreparedStatement statement, CharSequence sql, ResultSetProcessor processor, Object... params) throws SQLException, QException
   {
      STATEMENTS.add(String.valueOf(sql));
      super.executeStatement(statement, sql, processor, params);
   }
}
