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
import com.kingsrook.qqq.backend.core.model.actions.tables.delete.DeleteInput;
import com.kingsrook.qqq.backend.core.model.actions.tables.insert.InsertInput;
import com.kingsrook.qqq.backend.core.model.actions.tables.update.UpdateInput;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.model.metadata.tables.QTableMetaData;
import com.kingsrook.qqq.backend.core.model.session.QSession;
import com.kingsrook.qqq.backend.core.model.statusmessages.BadInputStatusMessage;
import com.kingsrook.qqq.backend.core.model.statusmessages.PermissionDeniedMessage;
import com.kingsrook.qqq.backend.core.utils.StringUtils;


/*******************************************************************************
 ** Keeps personal rows personal (design section 7.1), in the core actions:
 ** - Subscriptions: anyone with alerts.view subscribes themselves (the user
 **   id is set from the session); only alerts.admin may create team or
 **   channel subscriptions or subscribe someone else. A subscription is a
 **   user's, or a team's or channel's, and stays so: its kind is one of the
 **   declared values exactly, a team or channel subscription carries no
 **   user, and no save moves one between a user's and the other kinds.
 ** - My Alert Settings: the user id is the session's.
 ** - The user of a personal row is not an editable field, so no person's
 **   save sets it: an admin creates a row for someone else with the table's
 **   action (AlertsCreateForUser), which is the qbit's own write; a save
 **   that names another user, or would change a row's user, is refused, for
 **   an admin as for anyone.
 ** - Mutes: the creator is recorded; only alerts.admin may make, change or
 **   delete a mute that suppresses alerts (SUPPRESS_ALERTS, a maintenance
 **   window), others only silence.
 ** An update is judged with its stored row (StoredRows): on the row as the
 ** save would leave it, and refused when it has no stored row.
 *******************************************************************************/
public class AlertsSubscriptionCustomizer implements TableCustomizerInterface
{
   public static final String FOR_ANOTHER_USER_MESSAGE = "The user is not set in a save. To create this for another user, use the table's action for it (Subscribe a user, Create for a user).";
   public static final String USER_NOT_CHANGED_MESSAGE = "The user cannot be changed. Delete this and create one for the other user.";
   public static final String KIND_NOT_CHANGED_MESSAGE = "A subscription stays a user's, or a team's or channel's. Delete this and create the other kind.";
   public static final String NO_USER_ON_KIND_MESSAGE  = "A team or channel subscription has no user.";
   public static final String MAINTENANCE_MESSAGE      = "Only alerts admins can create, change or delete maintenance windows that suppress alerts.";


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
      if(AlertsSecurity.isSystemUser())
      {
         return (records);
      }
      for(QRecord record : records)
      {
         apply(insertInput.getTable(), record, insertInput.getInputSource(), null);
      }
      return (records);
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   @Override
   public List<QRecord> preUpdate(UpdateInput updateInput, List<QRecord> records, boolean isPreview, Optional<List<QRecord>> oldRecordList) throws QException
   {
      if(AlertsSecurity.isSystemUser())
      {
         return (records);
      }
      StoredRows storedRows = StoredRows.of(updateInput.getTable(), oldRecordList);
      for(QRecord record : records)
      {
         QRecord stored = storedRows.pair(record);
         if(stored != null)
         {
            apply(updateInput.getTable(), record, updateInput.getInputSource(), stored);
         }
      }
      return (records);
   }



   /*******************************************************************************
    ** A maintenance window is an admin's to end as it is to make: someone who
    ** is not an admin does not delete a mute that suppresses alerts. The
    ** records here are the stored rows.
    *******************************************************************************/
   @Override
   public List<QRecord> preDelete(DeleteInput deleteInput, List<QRecord> records, boolean isPreview) throws QException
   {
      QSession session = QContext.getQSession();
      if(AlertsSecurity.isSystemUser() || !AlertsMute.TABLE_NAME.equals(deleteInput.getTableName()) || (session != null && session.hasPermission(AlertsQBitConfig.PERMISSION_ADMIN)))
      {
         return (records);
      }
      for(QRecord record : records)
      {
         if(AlertsPossibleValues.MuteEffect.SUPPRESS_ALERTS.name().equals(record.getValueString("effect")))
         {
            record.addError(new PermissionDeniedMessage(MAINTENANCE_MESSAGE));
         }
      }
      return (records);
   }



   /*******************************************************************************
    ** The user of a new personal row: the session user, unless an admin's
    ** write that is not a person's save (the table's action) names someone.
    ** Naming someone else is refused in a person's save, for an admin as for
    ** anyone, and in any write by someone who is not an admin. A refused
    ** record still gets the session user, so the owner lock adds no second,
    ** misleading error to it. A user id the field cannot hold whole is
    ** refused: stored shortened it would be another user's.
    *******************************************************************************/
   public static void stampUser(QTableMetaData table, QRecord record, InputSource inputSource, String sessionUserId, boolean admin)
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

      Integer maxLength = table.getField("userId").getMaxLength();
      String  stamped   = record.getValueString("userId");
      if(maxLength != null && stamped != null && stamped.length() > maxLength)
      {
         record.addError(new BadInputStatusMessage("The user id is longer than " + maxLength + " characters."));
         record.setValue("userId", sessionUserId);
      }
   }



   /*******************************************************************************
    ** True when a person's own save of an existing row carries a user other
    ** than the stored one (no value and blank are the same). A save that
    ** carries a user and has no stored row to compare it with is a change.
    *******************************************************************************/
   public static boolean changesUser(InputSource inputSource, QRecord record, QRecord stored)
   {
      if(inputSource != QInputSource.USER || !record.getValues().containsKey("userId"))
      {
         return (false);
      }
      if(stored == null)
      {
         return (true);
      }
      String given = StringUtils.hasContent(record.getValueString("userId")) ? record.getValueString("userId") : null;
      String kept  = StringUtils.hasContent(stored.getValueString("userId")) ? stored.getValueString("userId") : null;
      return (!Objects.equals(given, kept));
   }



   /*******************************************************************************
    ** Stamp or check one record of a write that is not the qbit's own: a
    ** create (no stored row), or an update with the row that is stored.
    *******************************************************************************/
   static void apply(QTableMetaData table, QRecord record, InputSource inputSource, QRecord stored)
   {
      QSession session = QContext.getQSession();
      String   userId  = AlertsSecurity.userId(session);
      boolean  admin   = session != null && session.hasPermission(AlertsQBitConfig.PERMISSION_ADMIN);

      switch(table.getName())
      {
         case AlertsSubscription.TABLE_NAME -> applyToSubscription(table, record, inputSource, stored, userId, admin);
         case AlertsUserPreference.TABLE_NAME ->
         {
            if(stored == null)
            {
               stampUser(table, record, inputSource, userId, admin);
            }
            else if(changesUser(inputSource, record, stored))
            {
               record.addError(new BadInputStatusMessage(USER_NOT_CHANGED_MESSAGE));
            }
         }
         case AlertsMute.TABLE_NAME ->
         {
            if(stored == null)
            {
               record.setValue("createdByUserId", userId);
            }
            /////////////////////////////////////////////////////////////////////
            // the effect the mute has now and the one the save would leave   //
            // it with: someone who is not an admin neither changes a         //
            // maintenance window nor makes one, whichever fields are sent    //
            /////////////////////////////////////////////////////////////////////
            StoredRows.requireDeclaredValue(record, table, "effect", AlertsPossibleValues.MuteEffect.values());
            String suppress = AlertsPossibleValues.MuteEffect.SUPPRESS_ALERTS.name();
            String saved    = (stored == null ? record : StoredRows.asSaved(stored, record)).getValueString("effect");
            if(!admin && (suppress.equals(saved) || (stored != null && suppress.equals(stored.getValueString("effect")))))
            {
               record.addError(new PermissionDeniedMessage(MAINTENANCE_MESSAGE));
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



   /*******************************************************************************
    ** A subscription: whose it is, and that it stays that kind.
    *******************************************************************************/
   private static void applyToSubscription(QTableMetaData table, QRecord record, InputSource inputSource, QRecord stored, String userId, boolean admin)
   {
      String  user     = AlertsPossibleValues.SubscriberType.USER.name();
      boolean declared = StoredRows.requireDeclaredValue(record, table, "subscriberType", AlertsPossibleValues.SubscriberType.values());

      QRecord saved;
      if(stored == null)
      {
         record.setValue("createdByUserId", userId);
         if(!StringUtils.hasContent(record.getValueString("subscriberType")))
         {
            record.setValue("subscriberType", user);
         }
         saved = record;
         //////////////////////////////////////////////////////////////////////
         // a kind that is not a declared one is refused; it is stamped as   //
         // a user's would be, so the owner lock adds no second error to it  //
         //////////////////////////////////////////////////////////////////////
         if(!declared || user.equals(record.getValueString("subscriberType")))
         {
            stampUser(table, record, inputSource, userId, admin);
         }
         else if(StringUtils.hasContent(record.getValueString("userId")))
         {
            record.addError(new BadInputStatusMessage(NO_USER_ON_KIND_MESSAGE));
         }
      }
      else
      {
         saved = StoredRows.asSaved(stored, record);
         if(changesUser(inputSource, record, stored))
         {
            record.addError(new BadInputStatusMessage(USER_NOT_CHANGED_MESSAGE));
         }
         if(declared && user.equals(stored.getValueString("subscriberType")) != user.equals(saved.getValueString("subscriberType")))
         {
            record.addError(new BadInputStatusMessage(KIND_NOT_CHANGED_MESSAGE));
         }
      }
      if(!declared)
      {
         return;
      }

      String subscriberType = saved.getValueString("subscriberType");
      if(!admin && !user.equals(subscriberType))
      {
         record.addError(new PermissionDeniedMessage("Only alerts admins can subscribe a team or a channel."));
      }
      if(AlertsPossibleValues.SubscriberType.TEAM.name().equals(subscriberType) && saved.getValue("teamId") == null)
      {
         record.addError(new BadInputStatusMessage("Choose the team to subscribe."));
      }
      if(AlertsPossibleValues.SubscriberType.CHANNEL.name().equals(subscriberType) && saved.getValue("channelId") == null)
      {
         record.addError(new BadInputStatusMessage("Choose the channel to subscribe."));
      }
   }
}
