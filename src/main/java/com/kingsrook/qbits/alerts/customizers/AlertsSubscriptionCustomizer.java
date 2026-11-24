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


import java.util.List;
import java.util.Objects;
import java.util.Optional;
import com.kingsrook.qbits.alerts.AlertsQBitConfig;
import com.kingsrook.qbits.alerts.AlertsSecurity;
import com.kingsrook.qbits.alerts.model.AlertsMute;
import com.kingsrook.qbits.alerts.model.AlertsPossibleValues;
import com.kingsrook.qbits.alerts.model.AlertsSubscription;
import com.kingsrook.qbits.alerts.model.AlertsUserPreference;
import com.kingsrook.qqq.backend.core.actions.customizers.AbstractPreInsertCustomizer;
import com.kingsrook.qqq.backend.core.actions.customizers.TableCustomizerInterface;
import com.kingsrook.qqq.backend.core.context.QContext;
import com.kingsrook.qqq.backend.core.exceptions.QException;
import com.kingsrook.qqq.backend.core.model.actions.tables.InputSource;
import com.kingsrook.qqq.backend.core.model.actions.tables.QInputSource;
import com.kingsrook.qqq.backend.core.model.actions.tables.insert.InsertInput;
import com.kingsrook.qqq.backend.core.model.actions.tables.update.UpdateInput;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.model.session.QSession;
import com.kingsrook.qqq.backend.core.model.statusmessages.BadInputStatusMessage;
import com.kingsrook.qqq.backend.core.model.statusmessages.PermissionDeniedMessage;
import com.kingsrook.qqq.backend.core.utils.StringUtils;


/*******************************************************************************
 ** Keeps personal rows personal (design section 7.1), in the core actions:
 ** - Subscriptions: anyone with alerts.view subscribes themselves (the user
 **   id is set from the session); only alerts.admin may create team or
 **   channel subscriptions or subscribe someone else.
 ** - My Alert Settings: the user id is the session's.
 ** - The user of a personal row is not an editable field, so no person's
 **   save sets it: an admin creates a row for someone else with the table's
 **   action (AlertsCreateForUser), which is the qbit's own write; a save
 **   that names another user, or would change a row's user, is refused, for
 **   an admin as for anyone.
 ** - Mutes: the creator is recorded; only alerts.admin may suppress alerts
 **   (SUPPRESS_ALERTS, a maintenance window), others only silence.
 *******************************************************************************/
public class AlertsSubscriptionCustomizer implements TableCustomizerInterface
{
   public static final String FOR_ANOTHER_USER_MESSAGE = "The user is not set in a save. To create this for another user, use the table's action for it (Subscribe a user, Create for a user).";
   public static final String USER_NOT_CHANGED_MESSAGE = "The user cannot be changed. Delete this and create one for the other user.";


   /*******************************************************************************
    ** Personal rows: stamp the user before QQQ's required-field and
    ** record-lock checks, so they check the value this customizer sets. A
    ** person's own create sends no user (it is not an editable field) and
    ** still passes the owner lock. Mutes have no such field and are checked
    ** after QQQ's validations, with their defaults applied, as before.
    *******************************************************************************/
   @Override
   public AbstractPreInsertCustomizer.WhenToRun whenToRunPreInsert(InsertInput insertInput, boolean isPreview)
   {
      return (AlertsMute.TABLE_NAME.equals(insertInput.getTableName()) ? AbstractPreInsertCustomizer.WhenToRun.AFTER_ALL_VALIDATIONS : AbstractPreInsertCustomizer.WhenToRun.BEFORE_ALL_VALIDATIONS);
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   @Override
   public List<QRecord> preInsert(InsertInput insertInput, List<QRecord> records, boolean isPreview) throws QException
   {
      for(QRecord record : records)
      {
         apply(insertInput.getTableName(), record, true, insertInput.getInputSource(), null);
      }
      return (records);
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   @Override
   public List<QRecord> preUpdate(UpdateInput updateInput, List<QRecord> records, boolean isPreview, Optional<List<QRecord>> oldRecordList) throws QException
   {
      for(QRecord record : records)
      {
         QRecord stored = oldRecordList.flatMap(old -> old.stream().filter(o -> o.getValue("id") != null && String.valueOf(o.getValue("id")).equals(String.valueOf(record.getValue("id")))).findFirst()).orElse(null);
         apply(updateInput.getTableName(), record, false, updateInput.getInputSource(), stored);
      }
      return (records);
   }



   /*******************************************************************************
    ** The user of a new personal row: the session user, unless an admin's
    ** write that is not a person's save (the table's action) names someone.
    ** Naming someone else is refused in a person's save, for an admin as for
    ** anyone, and in any write by someone who is not an admin. A refused
    ** record still gets the session user, so the owner lock adds no second,
    ** misleading error to it.
    *******************************************************************************/
   public static void stampUser(QRecord record, InputSource inputSource, String sessionUserId, boolean admin)
   {
      String  given   = record.getValueString("userId");
      boolean another = StringUtils.hasContent(given) && !given.equals(sessionUserId);
      boolean refused = another && (!admin || inputSource == QInputSource.USER);
      if(refused)
      {
         record.addError(new BadInputStatusMessage(FOR_ANOTHER_USER_MESSAGE));
      }
      if(refused || !admin || record.getValue("userId") == null)
      {
         record.setValue("userId", sessionUserId);
      }
   }



   /*******************************************************************************
    ** True when a person's own save of an existing row carries a user other
    ** than the stored one (no value and blank are the same).
    *******************************************************************************/
   public static boolean changesUser(InputSource inputSource, QRecord record, QRecord stored)
   {
      if(inputSource != QInputSource.USER || stored == null || !record.getValues().containsKey("userId"))
      {
         return (false);
      }
      String given = StringUtils.hasContent(record.getValueString("userId")) ? record.getValueString("userId") : null;
      String kept  = StringUtils.hasContent(stored.getValueString("userId")) ? stored.getValueString("userId") : null;
      return (!Objects.equals(given, kept));
   }



   /*******************************************************************************
    ** Stamp or check one record.
    *******************************************************************************/
   static void apply(String tableName, QRecord record, boolean isInsert, InputSource inputSource, QRecord stored)
   {
      if(AlertsSecurity.isSystemUser())
      {
         return;
      }

      QSession session = QContext.getQSession();
      String   userId  = AlertsSecurity.userId(session);
      boolean  admin   = session != null && session.hasPermission(AlertsQBitConfig.PERMISSION_ADMIN);

      switch(tableName)
      {
         case AlertsSubscription.TABLE_NAME ->
         {
            String subscriberType = record.getValueString("subscriberType");
            if(isInsert)
            {
               record.setValue("createdByUserId", userId);
               if(subscriberType == null)
               {
                  subscriberType = AlertsPossibleValues.SubscriberType.USER.name();
                  record.setValue("subscriberType", subscriberType);
               }
               if(AlertsPossibleValues.SubscriberType.USER.name().equals(subscriberType))
               {
                  stampUser(record, inputSource, userId, admin);
               }
            }
            else if(changesUser(inputSource, record, stored))
            {
               record.addError(new BadInputStatusMessage(USER_NOT_CHANGED_MESSAGE));
            }
            if(!admin && subscriberType != null && !AlertsPossibleValues.SubscriberType.USER.name().equals(subscriberType))
            {
               record.addError(new PermissionDeniedMessage("Only alerts admins can subscribe a team or a channel."));
            }
            if(AlertsPossibleValues.SubscriberType.TEAM.name().equals(subscriberType) && record.getValue("teamId") == null)
            {
               record.addError(new BadInputStatusMessage("Choose the team to subscribe."));
            }
            if(AlertsPossibleValues.SubscriberType.CHANNEL.name().equals(subscriberType) && record.getValue("channelId") == null)
            {
               record.addError(new BadInputStatusMessage("Choose the channel to subscribe."));
            }
         }
         case AlertsUserPreference.TABLE_NAME ->
         {
            if(isInsert)
            {
               stampUser(record, inputSource, userId, admin);
            }
            else if(changesUser(inputSource, record, stored))
            {
               record.addError(new BadInputStatusMessage(USER_NOT_CHANGED_MESSAGE));
            }
         }
         case AlertsMute.TABLE_NAME ->
         {
            if(isInsert)
            {
               record.setValue("createdByUserId", userId);
            }
            if(!admin && AlertsPossibleValues.MuteEffect.SUPPRESS_ALERTS.name().equals(record.getValueString("effect")))
            {
               record.addError(new PermissionDeniedMessage("Only alerts admins can create maintenance windows that suppress alerts."));
            }
         }
         default ->
         {
            //////////////////////////////
            // nothing for other tables //
            //////////////////////////////
         }
      }
   }
}
