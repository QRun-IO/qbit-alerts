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

package com.kingsrook.qbits.alerts.processes;


import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.kingsrook.qbits.alerts.AlertsQBitConfig;
import com.kingsrook.qbits.alerts.model.AlertsNotificationPreference;
import com.kingsrook.qbits.alerts.model.AlertsPossibleValues;
import com.kingsrook.qbits.alerts.model.AlertsSubscription;
import com.kingsrook.qbits.alerts.model.AlertsUserPreference;
import com.kingsrook.qqq.backend.core.actions.permissions.fieldaccess.FieldAccessHelper;
import com.kingsrook.qqq.backend.core.actions.processes.BackendStep;
import com.kingsrook.qqq.backend.core.actions.tables.InsertAction;
import com.kingsrook.qqq.backend.core.context.QContext;
import com.kingsrook.qqq.backend.core.exceptions.QException;
import com.kingsrook.qqq.backend.core.exceptions.QPermissionDeniedException;
import com.kingsrook.qqq.backend.core.exceptions.QUserFacingException;
import com.kingsrook.qqq.backend.core.model.actions.processes.RunBackendStepInput;
import com.kingsrook.qqq.backend.core.model.actions.processes.RunBackendStepOutput;
import com.kingsrook.qqq.backend.core.model.actions.tables.QInputSource;
import com.kingsrook.qqq.backend.core.model.actions.tables.insert.InsertInput;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.model.metadata.fields.QFieldMetaData;
import com.kingsrook.qqq.backend.core.model.metadata.processes.QFrontendStepMetaData;
import com.kingsrook.qqq.backend.core.model.metadata.processes.QProcessMetaData;
import com.kingsrook.qqq.backend.core.model.metadata.tables.QFieldSection;
import com.kingsrook.qqq.backend.core.model.metadata.tables.QTableMetaData;
import com.kingsrook.qqq.backend.core.model.session.QSession;
import com.kingsrook.qqq.backend.core.utils.CollectionUtils;
import com.kingsrook.qqq.backend.core.utils.StringUtils;
import com.kingsrook.qqq.backend.core.utils.ValueUtils;


/*******************************************************************************
 ** The table actions with which an Alerts admin creates a personal row for
 ** another user: a subscription, alert settings, or notification settings for
 ** one category.
 **
 ** The user of a personal row is not an editable field: a person's own
 ** create gets their id from the session and no save sets it. Creating one
 ** for someone else is therefore an action, not a create form with a user
 ** field: the admin names the user and fills in the row's own fields, and
 ** the step writes the row as the qbit's own write (the system input source,
 ** after checking the admin permission and that the admin may write each
 ** field filled in) in the admin's session, so the table rules, the record
 ** locks and the audit apply and name the admin.
 *******************************************************************************/
public final class AlertsCreateForUser
{
   public static final String SUBSCRIBE_USER               = "alertsSubscribeUser";
   public static final String CREATE_ALERT_SETTINGS        = "alertsCreateAlertSettingsForUser";
   public static final String CREATE_NOTIFICATION_SETTINGS = "alertsCreateNotificationSettingsForUser";

   public static final String STEP_INPUT     = "input";
   public static final String FIELD_USER     = "alertsForUserId";
   public static final String RESULT_MESSAGE = "alertsResultMessage";

   ////////////////////////////////////////////////////////////////////////////
   // fields of a subscription that say who it is for: an action for a user  //
   // makes a USER subscription, so none of them is asked                    //
   ////////////////////////////////////////////////////////////////////////////
   private static final Set<String> NOT_ASKED = Set.of("userId", "subscriberType", "teamId", "channelId");



   /*******************************************************************************
    **
    *******************************************************************************/
   private AlertsCreateForUser()
   {
   }



   /*******************************************************************************
    ** The table each action creates a row of, by process name.
    *******************************************************************************/
   public static Map<String, String> tablesByProcess()
   {
      Map<String, String> tables = new LinkedHashMap<>();
      tables.put(SUBSCRIBE_USER, AlertsSubscription.TABLE_NAME);
      tables.put(CREATE_ALERT_SETTINGS, AlertsUserPreference.TABLE_NAME);
      tables.put(CREATE_NOTIFICATION_SETTINGS, AlertsNotificationPreference.TABLE_NAME);
      return (tables);
   }



   /*******************************************************************************
    ** The action's label.
    *******************************************************************************/
   public static String label(String processName)
   {
      return (SUBSCRIBE_USER.equals(processName) ? "Subscribe a user" : "Create for a user");
   }



   /*******************************************************************************
    ** What the action creates, for its result line.
    *******************************************************************************/
   static String noun(String processName)
   {
      return switch(processName)
      {
         case SUBSCRIBE_USER -> "subscription";
         case CREATE_ALERT_SETTINGS -> "alert settings";
         default -> "notification settings";
      };
   }



   /*******************************************************************************
    ** The action's form: the user, then the table's own editable fields, in
    ** the order of its sections, each as the table declares it (label, type,
    ** choices, default), so the form stays in step with the table.
    *******************************************************************************/
   public static List<QFieldMetaData> formFields(QTableMetaData table)
   {
      List<QFieldMetaData> fields = new ArrayList<>();
      fields.add(new QFieldMetaData(FIELD_USER, table.getField("userId").getType()).withLabel("User (user id)").withIsRequired(true).withMaxLength(table.getField("userId").getMaxLength()));
      for(QFieldSection section : CollectionUtils.nonNullList(table.getSections()))
      {
         for(String name : CollectionUtils.nonNullList(section.getFieldNames()))
         {
            QFieldMetaData field = table.getField(name);
            if(field.getIsEditable() && !field.getIsHidden() && !name.equals(table.getPrimaryKeyField()) && !NOT_ASKED.contains(name))
            {
               fields.add(field.clone());
            }
         }
      }
      return (fields);
   }



   /*******************************************************************************
    ** Create the row for the named user.
    *******************************************************************************/
   public static class Create implements BackendStep
   {
      /*******************************************************************************
       **
       *******************************************************************************/
      @Override
      public void run(RunBackendStepInput input, RunBackendStepOutput output) throws QException
      {
         QSession session = QContext.getQSession();
         if(session == null || !session.hasPermission(AlertsQBitConfig.PERMISSION_ADMIN))
         {
            throw (new QPermissionDeniedException("Only Alerts admins can create this for another user."));
         }

         QProcessMetaData process   = QContext.getQInstance().getProcess(input.getProcessName());
         String           tableName = tablesByProcess().get(input.getProcessName());
         if(process == null || tableName == null)
         {
            throw (new QException("Not a create-for-a-user action: " + input.getProcessName()));
         }

         String userId = input.getValueString(FIELD_USER);
         if(!StringUtils.hasContent(userId))
         {
            throw (new QUserFacingException("Enter the id of the user this is for."));
         }

         QRecord record = new QRecord();
         for(QFieldMetaData field : ((QFrontendStepMetaData) process.getFrontendStep(STEP_INPUT)).getFormFields())
         {
            Serializable value = input.getValue(field.getName());
            if(FIELD_USER.equals(field.getName()) || value == null || (value instanceof String string && !StringUtils.hasContent(string)))
            {
               continue;
            }
            try
            {
               record.setValue(field.getName(), ValueUtils.getValueAsFieldType(field.getType(), value));
            }
            catch(Exception e)
            {
               throw (new QUserFacingException("That is not a value " + field.getLabel() + " can take."));
            }
         }

         //////////////////////////////////////////////////////////////////////////
         // QQQ holds a person's save to the field access policies and not the   //
         // qbit's own write, which the one below is: so hold the admin to them  //
         // here, for the fields the admin filled in                             //
         //////////////////////////////////////////////////////////////////////////
         FieldAccessHelper.assertWritesAllowed(QContext.getQInstance().getTable(tableName), List.of(record));

         //////////////////////////////////////////////////////////////////////////
         // the user as given, less the space around it: an id is one user's     //
         // exactly, as the session carries it, so nothing else is changed. The  //
         // table refuses one it cannot hold whole                               //
         //////////////////////////////////////////////////////////////////////////
         record.setValue("userId", userId.trim());
         if(AlertsSubscription.TABLE_NAME.equals(tableName))
         {
            record.setValue("subscriberType", AlertsPossibleValues.SubscriberType.USER.name());
         }

         //////////////////////////////////////////////////////////////////////////
         // the qbit's own write, decided here: not a person's save of the user  //
         // field. In the admin's session, so the table's customizers, the       //
         // record locks and the audit apply and record the admin                //
         //////////////////////////////////////////////////////////////////////////
         QRecord inserted = new InsertAction().execute(new InsertInput(tableName).withInputSource(QInputSource.SYSTEM).withRecord(record)).getRecords().get(0);
         if(CollectionUtils.nullSafeHasContents(inserted.getErrors()))
         {
            throw (new QUserFacingException(inserted.getErrors().get(0).getMessage()));
         }
         output.addValue(RESULT_MESSAGE, "Created " + noun(input.getProcessName()) + " " + inserted.getValue("id") + " for " + inserted.getValueString("userId") + ".");
      }
   }
}
