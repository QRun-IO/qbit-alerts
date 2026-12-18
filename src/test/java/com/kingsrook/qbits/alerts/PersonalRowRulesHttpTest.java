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
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.kingsrook.qbits.alerts.customizers.AlertsNotificationCustomizer;
import com.kingsrook.qbits.alerts.customizers.AlertsSubscriptionCustomizer;
import com.kingsrook.qbits.alerts.engine.AlertsDb;
import com.kingsrook.qbits.alerts.model.AlertsMute;
import com.kingsrook.qbits.alerts.model.AlertsNotification;
import com.kingsrook.qbits.alerts.model.AlertsNotificationPreference;
import com.kingsrook.qbits.alerts.model.AlertsSubscription;
import com.kingsrook.qbits.alerts.model.AlertsTeam;
import com.kingsrook.qbits.alerts.model.AlertsUserPreference;
import com.kingsrook.qbits.alerts.processes.AlertsCreateForUser;
import com.kingsrook.qqq.backend.core.actions.customizers.TableCustomizerInterface;
import com.kingsrook.qqq.backend.core.actions.tables.InsertAction;
import com.kingsrook.qqq.backend.core.instances.AbstractQQQApplication;
import com.kingsrook.qqq.backend.core.model.actions.tables.QInputSource;
import com.kingsrook.qqq.backend.core.model.actions.tables.insert.InsertInput;
import com.kingsrook.qqq.backend.core.model.actions.tables.update.UpdateInput;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.model.metadata.QInstance;
import com.kingsrook.qqq.backend.core.model.metadata.code.QCodeReference;
import com.kingsrook.qqq.backend.core.utils.JsonUtils;
import com.kingsrook.qqq.middleware.javalin.QApplicationJavalinServer;
import com.kingsrook.qqq.middleware.javalin.specs.v1.MiddlewareVersionV1;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;


/*******************************************************************************
 ** The rules of the personal tables and of mutes hold whatever form a save
 ** takes, over real HTTP: the UI API table and process routes and the legacy
 ** table routes of one server (MOCK authentication, the sessionUUID cookie
 ** choosing the test user).
 **
 ** A rule is decided from the row that is stored and the values the save
 ** would leave in it. So it must hold when the id is written another way
 ** (a leading zero, a decimal form, a plus sign, a space around it), when a
 ** value arrives in another type (a number or text for a yes/no), when a
 ** choice is written in another case, on a create and on an update, for one
 ** record and for many. Each test states the rule and checks what is stored;
 ** where two QQQ cores answer a refused save with different statuses the
 ** test only requires a refusal.
 *******************************************************************************/
class PersonalRowRulesHttpTest extends BaseAlertsTest
{
   private static final String OTHER = "viewer-2";

   private static final List<String> PERSONAL_TABLES = List.of(AlertsSubscription.TABLE_NAME, AlertsUserPreference.TABLE_NAME, AlertsNotificationPreference.TABLE_NAME);
   private static final List<String> UPDATE_ROUTES   = List.of("v1", "legacy-json", "legacy-put", "legacy-form");
   private static final List<String> INSERT_ROUTES   = List.of("v1", "legacy-json", "legacy-form");
   private static final List<String> PROCESS_ROUTES  = List.of("/qqq/v1", "");

   ////////////////////////////////////////////////////////////////////////////
   // one id, the ways a route can write a number: the first is the usual    //
   // one, the next four name the same row to QQQ, the last two it rejects   //
   ////////////////////////////////////////////////////////////////////////////
   private static final List<String> ID_FORMS      = List.of("%d", "0%d", "00%d", "%d.0", "+%d", " %d", "%d ");
   private static final List<String> SAME_ROW_FORMS = List.of("%d", "0%d", "00%d", "%d.0", "+%d");

   private QApplicationJavalinServer server;
   private String                    root;
   private final HttpClient          client = HttpClient.newHttpClient();



   /*******************************************************************************
    ** One server with the UI API and the legacy routes.
    *******************************************************************************/
   @BeforeEach
   void startServer() throws Exception
   {
      qInstance.getAuthentication().setCustomizer(new QCodeReference(AlertsApiHttpTest.HttpSessionCustomizer.class));
      server = new QApplicationJavalinServer(new AbstractQQQApplication()
      {
         /***************************************************************************
          ** Use the test database and produced metadata.
          ***************************************************************************/
         @Override
         public QInstance defineQInstance()
         {
            return (qInstance);
         }
      }).withPort(0).withServeFrontendNext(false).withServeFrontendMaterialDashboard(false)
         .withServeLegacyUnversionedMiddlewareAPI(true).withStrictUiApiRoutes(false)
         .withMiddlewareVersionList(List.of(new MiddlewareVersionV1()));
      server.start();
      root = "http://127.0.0.1:" + server.getBoundPort();
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   @AfterEach
   void stopServer()
   {
      if(server != null)
      {
         server.stop();
      }
   }



   /*******************************************************************************
    ** Security notices are never muted in-app: no save leaves a SECURITY
    ** settings row muted or with an in-app minimum severity. Not an update of
    ** only the mute, by any route, with the id written any way and the mute
    ** sent as any type; not a create; not a muted row re-labelled SECURITY; not
    ** a bulk edit. The row's other settings still save with the id written
    ** another way.
    *******************************************************************************/
   @Test
   void securityNoticesStayUnmutedInAppWhateverFormTheSaveTakes() throws Exception
   {
      String table = AlertsNotificationPreference.TABLE_NAME;
      assertThat(json("POST", "/qqq/v1/table/" + table, VIEWER, Map.of("category", "SECURITY", "emailMode", "IMMEDIATE")).statusCode()).isEqualTo(200);
      Integer id = rows(table, VIEWER).get(0).getValueInteger("id");

      for(String form : ID_FORMS)
      {
         for(String route : UPDATE_ROUTES)
         {
            List<Map<String, Object>> mutes = new ArrayList<>(List.of(Map.of("inAppMuted", "true"), Map.of("inAppMuted", "TRUE"), Map.of("inAppMuted", "yes"), Map.of("inAppMuted", "Yes"),
               Map.of("inAppMinSeverity", "CRITICAL"), Map.of("inAppMuted", "true", "category", "SECURITY"), Map.of("inAppMuted", "true", "emailMode", "DAILY_DIGEST")));
            if(!"legacy-form".equals(route))
            {
               mutes.addAll(List.of(Map.of("inAppMuted", true), Map.of("inAppMuted", 1), Map.of("inAppMuted", 1.0), Map.of("inAppMuted", 2)));
            }
            for(Map<String, Object> body : mutes)
            {
               String               what   = route + " id [" + form.formatted(id) + "] " + body;
               HttpResponse<String> answer = update(route, table, form.formatted(id), VIEWER, body);
               QRecord              after  = byId(table, id);
               assertThat(after.getValueBoolean("inAppMuted")).as(what + ": " + answer.body()).isNotEqualTo(Boolean.TRUE);
               assertThat(after.getValue("inAppMinSeverity")).as(what + ": " + answer.body()).isNull();
               assertThat(after.getValueString("emailMode")).as(what + ": nothing of a refused save is stored").isEqualTo("IMMEDIATE");
               assertThat(answer.statusCode()).as(what + ": " + answer.body()).isGreaterThanOrEqualTo(400);
            }
         }
      }

      ///////////////////////////////////////////////////////////////////////
      // the same on a create, the mute in each type, by each route; and   //
      // a category that is not written exactly is not a category          //
      ///////////////////////////////////////////////////////////////////////
      int person = 30;
      for(String route : INSERT_ROUTES)
      {
         for(Object mute : List.of(true, "true", 1, "yes", "TRUE", 1.0))
         {
            for(String category : List.of("SECURITY", " SECURITY", "security", "Security"))
            {
               String               user    = "viewer-" + (person++);
               Map<String, Object>  body    = Map.of("category", category, "inAppMuted", mute);
               HttpResponse<String> created = insert(route, table, user, body);
               for(QRecord row : rows(table, user))
               {
                  assertThat(row.getValueString("category")).as(route + " " + body + ": " + created.body()).isEqualTo("SECURITY");
                  assertThat(row.getValueBoolean("inAppMuted")).as(route + " " + body + ": " + created.body()).isNotEqualTo(Boolean.TRUE);
               }
            }
         }
      }

      ///////////////////////////////////////////////////////////////////////
      // a muted row of another category does not become a SECURITY row    //
      ///////////////////////////////////////////////////////////////////////
      assertThat(json("POST", "/qqq/v1/table/" + table, MANAGER, Map.of("category", "JOB", "inAppMuted", true)).statusCode()).isEqualTo(200);
      Integer job = rows(table, MANAGER).get(0).getValueInteger("id");
      for(String form : ID_FORMS)
      {
         for(String route : UPDATE_ROUTES)
         {
            for(String category : List.of("SECURITY", "security", " SECURITY"))
            {
               HttpResponse<String> answer = update(route, table, form.formatted(job), MANAGER, Map.of("category", category));
               assertThat(answer.statusCode()).as(route + " " + form + " " + category + ": " + answer.body()).isGreaterThanOrEqualTo(400);
               assertThat(byId(table, job).getValueString("category")).as(route + " " + form + " " + category).isEqualTo("JOB");
            }
         }
      }

      ///////////////////////////////////////////////////////////////////////
      // many rows at once: bulk edit changes what it may (the control)    //
      // and never the mute of the SECURITY row                            //
      ///////////////////////////////////////////////////////////////////////
      int edits = 0;
      for(String prefix : PROCESS_ROUTES)
      {
         for(String ids : List.of(String.valueOf(id), "0" + id))
         {
            String mode = edits++ % 2 == 0 ? "OFF" : "IMMEDIATE";
            bulkEdit(prefix, table, VIEWER, ids, Map.of("emailMode", mode));
            assertThat(byId(table, id).getValueString("emailMode")).as("bulk edit " + prefix + " of ids " + ids + " writes").isEqualTo(mode);
            for(Object mute : List.of(true, "yes", "TRUE"))
            {
               bulkEdit(prefix, table, VIEWER, ids, Map.of("inAppMuted", mute));
               assertThat(byId(table, id).getValueBoolean("inAppMuted")).as("bulk edit " + prefix + " of ids " + ids + " with " + mute).isNotEqualTo(Boolean.TRUE);
            }
         }
      }

      ///////////////////////////////////////////////////////////////////////
      // the row's other settings save, the id written the usual way or    //
      // another way that names the same row                               //
      ///////////////////////////////////////////////////////////////////////
      int n = 0;
      for(String form : SAME_ROW_FORMS)
      {
         for(String route : UPDATE_ROUTES)
         {
            String               mode   = n++ % 2 == 0 ? "OFF" : "IMMEDIATE";
            HttpResponse<String> answer = update(route, table, form.formatted(id), VIEWER, Map.of("emailMode", mode, "inAppMuted", "false"));
            assertThat(answer.statusCode()).as(route + " " + form + ": " + answer.body()).isEqualTo(200);
            assertThat(byId(table, id).getValueString("emailMode")).as(route + " " + form).isEqualTo(mode);
         }
      }
   }



   /*******************************************************************************
    ** A mute is stored as it was judged, whatever type the save sent: the
    ** number one and the texts true and yes, in any case, mute; zero and the
    ** texts false and no do not. So a rule decided on the mute and the row
    ** agree. (Values every QQQ core this runs on reads the same way; what a
    ** core makes of other text is its own, and is either stored as judged or
    ** refused.)
    *******************************************************************************/
   @Test
   void aMuteIsStoredAsItWasJudged() throws Exception
   {
      String table  = AlertsNotificationPreference.TABLE_NAME;
      int    person = 60;
      for(String route : INSERT_ROUTES)
      {
         Map<Object, Boolean> sends = new LinkedHashMap<>(Map.of("true", true, "YES", true, "Yes", true, "no", false, "False", false, "0", false));
         if(!"legacy-form".equals(route))
         {
            sends.putAll(Map.of(true, true, 1, true, 0, false, false, false));
         }
         for(Map.Entry<Object, Boolean> sent : sends.entrySet())
         {
            String               what    = route + " " + sent.getKey() + " (" + sent.getKey().getClass().getSimpleName() + ")";
            String               user    = "viewer-" + (person++);
            HttpResponse<String> created = insert(route, table, user, Map.of("category", "JOB", "inAppMuted", sent.getKey()));
            assertThat(created.statusCode()).as(what + ": " + created.body()).isEqualTo(200);
            assertThat(rows(table, user).get(0).getValueBoolean("inAppMuted")).as(what).isEqualTo(sent.getValue());

            Integer id      = rows(table, user).get(0).getValueInteger("id");
            Object  flipped = sent.getValue() ? "no" : (sent.getKey() instanceof String ? (Object) "yes" : (Object) 1);
            assertThat(update(route, table, "0" + id, user, Map.of("inAppMuted", flipped)).statusCode()).as(what + " then " + flipped).isEqualTo(200);
            assertThat(byId(table, id).getValueBoolean("inAppMuted")).as(what + " then " + flipped).isEqualTo(!sent.getValue());
         }
      }
   }



   /*******************************************************************************
    ** The user of a personal row is the same after an Alerts admin's save as
    ** before it: a save that carries another user is refused whole, by every
    ** route, with the id written any way, for one row and for many. A save
    ** that sends the stored user back with a change is stored, the id written
    ** the usual way or another way that names the same row.
    *******************************************************************************/
   @Test
   void theUserOfAPersonalRowStaysTheSameInAnAdminsSave() throws Exception
   {
      for(String table : PERSONAL_TABLES)
      {
         assertThat(json("POST", "/qqq/v1/table/" + table, VIEWER, ownValues(table)).statusCode()).as(table).isEqualTo(200);
         assertThat(createFor(ADMIN, table, OTHER, ownValues(table)).get("type")).as(table).isEqualTo("COMPLETE");
         Integer mine   = rows(table, VIEWER).get(0).getValueInteger("id");
         Integer theirs = rows(table, OTHER).get(0).getValueInteger("id");
         String  field  = AlertsNotificationPreference.TABLE_NAME.equals(table) ? "emailMinSeverity" : AlertsUserPreference.TABLE_NAME.equals(table) ? "timeZone" : "scopeValue";
         String  one    = AlertsNotificationPreference.TABLE_NAME.equals(table) ? "CRITICAL" : AlertsUserPreference.TABLE_NAME.equals(table) ? "UTC" : "one";
         String  two    = AlertsNotificationPreference.TABLE_NAME.equals(table) ? "ERROR" : AlertsUserPreference.TABLE_NAME.equals(table) ? "America/Chicago" : "two";
         String  before = byId(table, theirs).getValueString(field);

         for(String form : ID_FORMS)
         {
            for(String route : UPDATE_ROUTES)
            {
               for(String user : List.of(ADMIN, "someone-else", OTHER.toUpperCase(), " " + OTHER, VIEWER))
               {
                  String               what   = table + " " + route + " id [" + form.formatted(theirs) + "] user [" + user + "]";
                  HttpResponse<String> answer = update(route, table, form.formatted(theirs), ADMIN, with(Map.of(field, one), "userId", user));
                  QRecord              after  = byId(table, theirs);
                  assertThat(after.getValueString("userId")).as(what + ": " + answer.body()).isEqualTo(OTHER);
                  assertThat(after.getValueString(field)).as(what + ": nothing of a refused save is stored").isEqualTo(before);
                  assertThat(answer.statusCode()).as(what + ": " + answer.body()).isGreaterThanOrEqualTo(400);
               }
            }
         }

         ////////////////////////////////////////////////////////////////////
         // no user is not the stored user: a save does not blank it       //
         ////////////////////////////////////////////////////////////////////
         List<HttpResponse<String>> blanked = new ArrayList<>();
         for(String path : List.of("/qqq/v1/table/", "/data/"))
         {
            blanked.add(raw("PATCH", path + table + "/" + theirs, ADMIN, "{\"userId\":null,\"" + field + "\":\"" + one + "\"}"));
            blanked.add(raw("PATCH", path + table + "/0" + theirs, ADMIN, "{\"userId\":\"\",\"" + field + "\":\"" + one + "\"}"));
         }
         blanked.add(send("PATCH", "/data/" + table + "/" + theirs, ADMIN, "userId=&" + field + "=" + encode(one)));
         for(HttpResponse<String> answer : blanked)
         {
            assertThat(answer.statusCode()).as(table + ": " + answer.body()).isGreaterThanOrEqualTo(400);
         }
         assertThat(byId(table, theirs).getValueString("userId")).as(table).isEqualTo(OTHER);
         assertThat(byId(table, theirs).getValueString(field)).as(table).isEqualTo(before);

         for(String prefix : PROCESS_ROUTES)
         {
            for(String ids : List.of(theirs + "," + mine, "0" + theirs + ",+" + mine))
            {
               bulkEdit(prefix, table, ADMIN, ids, Map.of("userId", ADMIN));
               assertThat(byId(table, theirs).getValueString("userId")).as(table + " bulk edit " + prefix + " " + ids).isEqualTo(OTHER);
               assertThat(byId(table, mine).getValueString("userId")).as(table + " bulk edit " + prefix + " " + ids).isEqualTo(VIEWER);
            }
         }

         int n = 0;
         for(String form : SAME_ROW_FORMS)
         {
            for(String route : UPDATE_ROUTES)
            {
               String               value  = n++ % 2 == 0 ? one : two;
               HttpResponse<String> answer = update(route, table, form.formatted(theirs), ADMIN, with(Map.of(field, value), "userId", OTHER));
               assertThat(answer.statusCode()).as(table + " " + route + " " + form + ": " + answer.body()).isEqualTo(200);
               assertThat(byId(table, theirs).getValueString(field)).as(table + " " + route + " " + form).isEqualTo(value);
               assertThat(byId(table, theirs).getValueString("userId")).as(table + " " + route + " " + form).isEqualTo(OTHER);
            }
         }
      }
   }



   /*******************************************************************************
    ** A subscription is a user's, or a team's or a channel's, and stays so.
    ** Its kind is one of the declared values, written exactly; a team or
    ** channel subscription carries no user; no save makes a user's
    ** subscription out of another kind, or the reverse. So no save makes a
    ** subscription that delivers to a user it was not created for with the
    ** action. A team subscription is still created and edited as before.
    *******************************************************************************/
   @Test
   void aSubscriptionIsAUsersOrATeamsOrAChannelsAndStaysSo() throws Exception
   {
      String  table  = AlertsSubscription.TABLE_NAME;
      Integer teamId = runtime.asSystem(() -> AlertsDb.insert(AlertsTeam.TABLE_NAME, new QRecord().withValue("name", "t1").withValue("label", "T1"))).getValueInteger("id");

      for(String route : INSERT_ROUTES)
      {
         for(String kind : List.of("user", " USER", "USER ", "User", "team", "Team", "nobody"))
         {
            Map<String, Object> body = new LinkedHashMap<>(Map.of("scopeType", "ALL", "minSeverity", "ERROR", "subscriberType", kind, "teamId", teamId));
            for(boolean named : List.of(false, true))
            {
               if(named)
               {
                  body.put("userId", OTHER);
               }
               HttpResponse<String> created = insert(route, table, ADMIN, body);
               assertThat(created.statusCode()).as(route + " " + body + ": " + created.body()).isGreaterThanOrEqualTo(400);
               assertThat(all(table)).as(route + " " + body + ": " + created.body()).isEmpty();
            }
         }

         ////////////////////////////////////////////////////////////////////
         // a team subscription with a user is not one: nothing is stored  //
         ////////////////////////////////////////////////////////////////////
         for(String user : List.of(OTHER, ADMIN))
         {
            HttpResponse<String> created = insert(route, table, ADMIN, Map.of("scopeType", "ALL", "subscriberType", "TEAM", "teamId", teamId, "userId", user));
            assertThat(created.statusCode()).as(route + " " + user + ": " + created.body()).isGreaterThanOrEqualTo(400);
            assertThat(all(table)).as(route + " " + user + ": " + created.body()).isEmpty();
         }
      }

      ///////////////////////////////////////////////////////////////////////
      // an admin creates a team subscription and edits it with a save of  //
      // some of its fields, as before                                     //
      ///////////////////////////////////////////////////////////////////////
      assertThat(json("POST", "/qqq/v1/table/" + table, ADMIN, Map.of("scopeType", "ALL", "subscriberType", "TEAM", "teamId", teamId)).statusCode()).isEqualTo(200);
      Integer team = all(table).get(0).getValueInteger("id");
      assertThat(byId(table, team).getValue("userId")).isNull();
      for(String route : UPDATE_ROUTES)
      {
         for(Map<String, Object> body : List.<Map<String, Object>>of(Map.of("minSeverity", "CRITICAL"), Map.of("subscriberType", "TEAM"), Map.of("subscriberType", "TEAM", "minSeverity", "ERROR")))
         {
            HttpResponse<String> answer = update(route, table, "0" + team, ADMIN, body);
            assertThat(answer.statusCode()).as(route + " " + body + ": " + answer.body()).isEqualTo(200);
         }
         assertThat(byId(table, team).getValueString("minSeverity")).as(route).isEqualTo("ERROR");
      }

      ///////////////////////////////////////////////////////////////////////
      // the kind of a subscription stays: a team's is not made a user's,  //
      // a user's is not made a team's                                     //
      ///////////////////////////////////////////////////////////////////////
      assertThat(json("POST", "/qqq/v1/table/" + table, ADMIN, Map.of("scopeType", "ALL")).statusCode()).isEqualTo(200);
      Integer own = rows(table, ADMIN).get(0).getValueInteger("id");
      Integer legacy = runtime.asSystem(() -> AlertsDb.insert(table, new QRecord().withValue("subscriberType", "TEAM").withValue("teamId", teamId).withValue("userId", OTHER)
         .withValue("scopeType", "ALL").withValue("minSeverity", "ERROR").withValue("events", "RAISED").withValue("deliveryMode", "IMMEDIATE").withValue("enabled", true))).getValueInteger("id");
      for(String form : ID_FORMS)
      {
         for(String route : UPDATE_ROUTES)
         {
            for(Integer id : List.of(team, legacy))
            {
               for(String kind : List.of("USER", "user", " USER"))
               {
                  HttpResponse<String> answer = update(route, table, form.formatted(id), ADMIN, Map.of("subscriberType", kind));
                  assertThat(answer.statusCode()).as(route + " " + form + " " + kind + ": " + answer.body()).isGreaterThanOrEqualTo(400);
                  assertThat(byId(table, id).getValueString("subscriberType")).as(route + " " + form + " " + kind).isEqualTo("TEAM");
               }
            }
            HttpResponse<String> answer = update(route, table, form.formatted(own), ADMIN, Map.of("subscriberType", "TEAM", "teamId", teamId));
            assertThat(answer.statusCode()).as(route + " " + form + ": " + answer.body()).isGreaterThanOrEqualTo(400);
            assertThat(byId(table, own).getValueString("subscriberType")).as(route + " " + form).isEqualTo("USER");
            assertThat(byId(table, own).getValue("teamId")).as(route + " " + form).isNull();
         }
      }
      assertThat(byId(table, legacy).getValueString("userId")).as("a row stored before is left as it was").isEqualTo(OTHER);

      ///////////////////////////////////////////////////////////////////////
      // someone who is not an admin has user subscriptions only, their    //
      // own: a save of some fields does not make one a team's             //
      ///////////////////////////////////////////////////////////////////////
      assertThat(json("POST", "/qqq/v1/table/" + table, VIEWER, Map.of("scopeType", "ALL")).statusCode()).isEqualTo(200);
      Integer viewers = rows(table, VIEWER).get(0).getValueInteger("id");
      for(String route : UPDATE_ROUTES)
      {
         for(Map<String, Object> body : List.<Map<String, Object>>of(Map.of("subscriberType", "TEAM", "teamId", teamId), Map.of("subscriberType", "team", "teamId", teamId)))
         {
            HttpResponse<String> answer = update(route, table, "0" + viewers, VIEWER, body);
            assertThat(answer.statusCode()).as(route + " " + body + ": " + answer.body()).isGreaterThanOrEqualTo(400);
            assertThat(byId(table, viewers).getValueString("subscriberType")).as(route + " " + body).isEqualTo("USER");
         }
         assertThat(update(route, table, "0" + viewers, VIEWER, Map.of("minSeverity", "CRITICAL")).statusCode()).as(route).isEqualTo(200);
      }
   }



   /*******************************************************************************
    ** Only an Alerts admin makes, changes or ends a maintenance window (a mute
    ** that suppresses alerts). A manager's save of some fields of one is
    ** refused whether or not it sends the effect, by every route, with the id
    ** written any way, for one row and for many; so is a save that would make
    ** a silence a maintenance window, the effect written exactly or not; so is
    ** a manager's delete of one. An admin's save of some fields is stored, and
    ** a manager still edits and deletes a silence.
    *******************************************************************************/
   @Test
   void onlyAnAdminMakesChangesOrEndsAMaintenanceWindow() throws Exception
   {
      String table = AlertsMute.TABLE_NAME;
      Map<String, Object> window = new LinkedHashMap<>(Map.of("name", "Narrow window", "effect", "SUPPRESS_ALERTS", "scopeType", "MONITOR", "scopeValue", "one-monitor",
         "startsAt", "2026-10-12T11:00:00Z", "endsAt", "2026-10-12T13:00:00Z"));
      assertThat(json("POST", "/qqq/v1/table/" + table, ADMIN, window).statusCode()).isEqualTo(200);
      Integer narrow = where(table, AlertsDb.eq("name", "Narrow window")).get(0).getValueInteger("id");
      String  ends   = String.valueOf(byId(table, narrow).getValue("endsAt"));

      for(String route : INSERT_ROUTES)
      {
         for(String effect : List.of("SUPPRESS_ALERTS", " SUPPRESS_ALERTS", "suppress_alerts", "Suppress_Alerts", "SUPPRESS_ALERTS "))
         {
            HttpResponse<String> created = insert(route, table, MANAGER, with(with(window, "name", "Manager window"), "effect", effect));
            assertThat(created.statusCode()).as(route + " [" + effect + "]: " + created.body()).isGreaterThanOrEqualTo(400);
            assertThat(where(table, AlertsDb.eq("name", "Manager window"))).as(route + " [" + effect + "]").isEmpty();
         }
      }

      for(String form : ID_FORMS)
      {
         for(String route : UPDATE_ROUTES)
         {
            for(Map<String, Object> body : List.<Map<String, Object>>of(Map.of("scopeType", "ALL", "scopeValue", "", "endsAt", "2036-10-12T13:00:00Z"), Map.of("enabled", "false"),
               Map.of("effect", "SILENCE_NOTIFICATIONS"), Map.of("effect", "SUPPRESS_ALERTS", "scopeType", "ALL"), Map.of("effect", "silence_notifications", "scopeType", "ALL")))
            {
               String               what   = route + " id [" + form.formatted(narrow) + "] " + body;
               HttpResponse<String> answer = update(route, table, form.formatted(narrow), MANAGER, body);
               QRecord              after  = byId(table, narrow);
               assertThat(after.getValueString("effect")).as(what + ": " + answer.body()).isEqualTo("SUPPRESS_ALERTS");
               assertThat(after.getValueString("scopeType")).as(what + ": " + answer.body()).isEqualTo("MONITOR");
               assertThat(after.getValueString("scopeValue")).as(what + ": " + answer.body()).isEqualTo("one-monitor");
               assertThat(String.valueOf(after.getValue("endsAt"))).as(what + ": " + answer.body()).isEqualTo(ends);
               assertThat(after.getValueBoolean("enabled")).as(what + ": " + answer.body()).isTrue();
               assertThat(answer.statusCode()).as(what + ": " + answer.body()).isGreaterThanOrEqualTo(400);
            }
         }
      }

      ///////////////////////////////////////////////////////////////////////
      // a manager makes and edits a silence; no save of theirs makes it   //
      // a maintenance window                                              //
      ///////////////////////////////////////////////////////////////////////
      assertThat(json("POST", "/qqq/v1/table/" + table, MANAGER, with(with(window, "name", "Manager silence"), "effect", "SILENCE_NOTIFICATIONS")).statusCode()).isEqualTo(200);
      Integer silence = where(table, AlertsDb.eq("name", "Manager silence")).get(0).getValueInteger("id");
      for(String form : ID_FORMS)
      {
         for(String route : UPDATE_ROUTES)
         {
            for(String effect : List.of("SUPPRESS_ALERTS", " SUPPRESS_ALERTS", "suppress_alerts", "Suppress_Alerts"))
            {
               HttpResponse<String> answer = update(route, table, form.formatted(silence), MANAGER, Map.of("effect", effect));
               assertThat(answer.statusCode()).as(route + " " + form + " [" + effect + "]: " + answer.body()).isGreaterThanOrEqualTo(400);
               assertThat(byId(table, silence).getValueString("effect")).as(route + " " + form + " [" + effect + "]").isEqualTo("SILENCE_NOTIFICATIONS");
            }
         }
      }

      for(String prefix : PROCESS_ROUTES)
      {
         String reason = "bulk " + prefix.length();
         bulkEdit(prefix, table, MANAGER, "0" + silence, Map.of("reason", reason));
         assertThat(byId(table, silence).getValueString("reason")).as("bulk edit " + prefix + " writes").isEqualTo(reason);
         bulkEdit(prefix, table, MANAGER, narrow + "," + silence, Map.of("scopeType", "ALL"));
         assertThat(byId(table, narrow).getValueString("scopeType")).as("bulk edit " + prefix).isEqualTo("MONITOR");
         bulkEdit(prefix, table, MANAGER, String.valueOf(silence), Map.of("effect", "SUPPRESS_ALERTS"));
         assertThat(byId(table, silence).getValueString("effect")).as("bulk edit " + prefix).isEqualTo("SILENCE_NOTIFICATIONS");
      }

      int n = 0;
      for(String form : SAME_ROW_FORMS)
      {
         for(String route : UPDATE_ROUTES)
         {
            String value = "monitor-" + (n++);
            assertThat(update(route, table, form.formatted(narrow), ADMIN, Map.of("scopeValue", value)).statusCode()).as(route + " " + form).isEqualTo(200);
            assertThat(byId(table, narrow).getValueString("scopeValue")).as(route + " " + form).isEqualTo(value);
            assertThat(update(route, table, form.formatted(silence), MANAGER, Map.of("scopeValue", value)).statusCode()).as(route + " " + form).isEqualTo(200);
            assertThat(byId(table, silence).getValueString("scopeValue")).as(route + " " + form).isEqualTo(value);
         }
      }
      assertThat(byId(table, narrow).getValueString("effect")).isEqualTo("SUPPRESS_ALERTS");

      ///////////////////////////////////////////////////////////////////////
      // a manager does not end the window: not by a delete with the id    //
      // written any way, not by a bulk delete with a silence of their own //
      ///////////////////////////////////////////////////////////////////////
      for(String form : ID_FORMS)
      {
         for(String path : List.of("/qqq/v1/table/", "/data/"))
         {
            HttpResponse<String> answer = send("DELETE", path + table + "/" + form.formatted(narrow).replace("+", "%2B").replace(" ", "%20"), MANAGER, null);
            assertThat(where(table, AlertsDb.eq("id", narrow))).as(path + " " + form + ": " + answer.body()).hasSize(1);
            assertThat(answer.statusCode() >= 400 || answer.body().contains("\"deletedRecordCount\":0")).as(path + " " + form + " says nothing was deleted: " + answer.body()).isTrue();
         }
      }
      for(String prefix : PROCESS_ROUTES)
      {
         runProcess(prefix, table + ".bulkDelete", MANAGER, "stepTimeoutMillis=60000&recordsParam=recordIds&recordIds=" + encode(narrow + "," + silence));
         assertThat(where(table, AlertsDb.eq("id", narrow))).as("bulk delete " + prefix).hasSize(1);
         assertThat(byId(table, narrow).getValueString("effect")).as("bulk delete " + prefix).isEqualTo("SUPPRESS_ALERTS");
      }
      assertThat(where(table, AlertsDb.eq("id", silence))).as("the bulk delete took the manager's silence").isEmpty();

      assertThat(json("POST", "/qqq/v1/table/" + table, MANAGER, with(with(window, "name", "Another silence"), "effect", "SILENCE_NOTIFICATIONS")).statusCode()).isEqualTo(200);
      Integer another = where(table, AlertsDb.eq("name", "Another silence")).get(0).getValueInteger("id");
      assertThat(send("DELETE", "/qqq/v1/table/" + table + "/0" + another, MANAGER, null).statusCode()).isLessThan(300);
      assertThat(where(table, AlertsDb.eq("id", another))).isEmpty();
      assertThat(send("DELETE", "/qqq/v1/table/" + table + "/0" + narrow, ADMIN, null).statusCode()).isLessThan(300);
      assertThat(where(table, AlertsDb.eq("id", narrow))).as("an admin ends the window").isEmpty();
   }



   /*******************************************************************************
    ** A notification keeps an audience that has its members: a save of only
    ** the members, or of only the kind of audience, is judged with the stored
    ** notification.
    *******************************************************************************/
   @Test
   void aNotificationKeepsAnAudienceWithItsMembers() throws Exception
   {
      String table  = AlertsNotification.TABLE_NAME;
      String author = "author-1";
      assertThat(json("POST", "/qqq/v1/table/" + table, author, Map.of("title", "Tonight", "severity", "INFO", "category", "SYSTEM", "audienceType", "USERS", "audienceValue", "viewer-1")).statusCode()).isEqualTo(200);
      Integer id = all(table).get(0).getValueInteger("id");

      for(String form : ID_FORMS)
      {
         for(String route : UPDATE_ROUTES)
         {
            HttpResponse<String> emptied = update(route, table, form.formatted(id), author, Map.of("audienceValue", ", ,"));
            assertThat(emptied.statusCode()).as(route + " " + form + ": " + emptied.body()).isGreaterThanOrEqualTo(400);
            assertThat(byId(table, id).getValueString("audienceValue")).as(route + " " + form).isEqualTo("viewer-1");
         }
      }
      for(String path : List.of("/qqq/v1/table/", "/data/"))
      {
         for(String body : List.of("{\"audienceValue\":null}", "{\"audienceValue\":\"\"}"))
         {
            HttpResponse<String> emptied = raw("PATCH", path + table + "/" + id, author, body);
            assertThat(emptied.statusCode()).as(path + " " + body + ": " + emptied.body()).isGreaterThanOrEqualTo(400);
            assertThat(byId(table, id).getValueString("audienceValue")).as(path + " " + body).isEqualTo("viewer-1");
         }
      }
      for(String route : UPDATE_ROUTES)
      {
         assertThat(update(route, table, "0" + id, author, Map.of("audienceType", "ROLES")).statusCode()).as(route + ": the stored members are the audience's").isEqualTo(200);
         assertThat(update(route, table, "0" + id, author, Map.of("audienceType", "USERS", "title", "Tonight, " + route)).statusCode()).as(route).isEqualTo(200);
         assertThat(byId(table, id).getValueString("title")).isEqualTo("Tonight, " + route);
      }
   }



   /*******************************************************************************
    ** The action stores the user id it is given, or refuses it: an id longer
    ** than the field holds is refused, not shortened; an id is one user's
    ** exactly, so the same letters in another case are another user's row.
    *******************************************************************************/
   @Test
   void theActionStoresTheUserIdItIsGivenOrRefusesIt() throws Exception
   {
      for(String table : PERSONAL_TABLES)
      {
         Map<String, Object> tooLong = createFor(ADMIN, table, "u".repeat(101), ownValues(table));
         assertThat(tooLong.get("type")).as(table + ": " + tooLong).isEqualTo("ERROR");
         assertThat(String.valueOf(tooLong.get("error"))).as(table).contains("100 characters");
         assertThat(all(table)).as(table).isEmpty();

         String longest = "u".repeat(100);
         assertThat(createFor(ADMIN, table, longest, ownValues(table)).get("type")).as(table).isEqualTo("COMPLETE");
         assertThat(rows(table, longest)).as(table + ": stored whole").hasSize(1);

         assertThat(createFor(ADMIN, table, OTHER.toUpperCase(), ownValues(table)).get("type")).as(table).isEqualTo("COMPLETE");
         Object id = rows(table, OTHER.toUpperCase()).get(0).getValue("id");
         assertThat(rows(table, OTHER)).as(table + ": not the row of the user written in lower case").isEmpty();
         assertThat(send("GET", "/qqq/v1/table/" + table + "/" + id, OTHER, null).statusCode()).as(table).isEqualTo(404);
      }
   }



   /*******************************************************************************
    ** A save is never judged without its stored row: a record that claims a
    ** key gets an error from the customizer when no stored row is paired with
    ** it, whether the key names no row, cannot be read, or QQQ handed over no
    ** stored rows. Over HTTP an id that names no row stores nothing.
    *******************************************************************************/
   @Test
   void aSaveWithoutItsStoredRowIsRefused() throws Exception
   {
      loginAs(MANAGER);
      Map<String, TableCustomizerInterface> customizers = Map.of(AlertsSubscription.TABLE_NAME, new AlertsSubscriptionCustomizer(), AlertsUserPreference.TABLE_NAME, new AlertsSubscriptionCustomizer(),
         AlertsMute.TABLE_NAME, new AlertsSubscriptionCustomizer(), AlertsNotificationPreference.TABLE_NAME, new AlertsNotificationCustomizer(), AlertsNotification.TABLE_NAME, new AlertsNotificationCustomizer());
      for(Map.Entry<String, TableCustomizerInterface> entry : customizers.entrySet())
      {
         for(Object key : List.of(7, "07", "seven", " 7"))
         {
            for(Optional<List<QRecord>> stored : List.<Optional<List<QRecord>>>of(Optional.empty(), Optional.of(List.of()), Optional.of(List.of(new QRecord().withValue("id", 8)))))
            {
               QRecord record = new QRecord().withValue("id", (Serializable) key).withValue("enabled", false);
               entry.getValue().preUpdate(new UpdateInput(entry.getKey()).withInputSource(QInputSource.USER), List.of(record), false, stored);
               assertThat(record.getErrors()).as(entry.getKey() + " key [" + key + "] stored " + stored).isNotEmpty();
            }
         }
      }

      for(String table : List.of(AlertsSubscription.TABLE_NAME, AlertsUserPreference.TABLE_NAME, AlertsNotificationPreference.TABLE_NAME, AlertsMute.TABLE_NAME))
      {
         for(String route : UPDATE_ROUTES)
         {
            assertThat(update(route, table, "424242", ADMIN, Map.of("enabled", "false")).statusCode()).as(table + " " + route).isGreaterThanOrEqualTo(400);
         }
         assertThat(all(table)).as(table).isEmpty();
      }
   }



   /*******************************************************************************
    ** Every record of a save of many is judged, each with its own values: the
    ** insert the bulk load makes (a person's insert of several records), with
    ** values as a file gives them (text).
    *******************************************************************************/
   @Test
   void everyRecordOfASaveOfManyIsJudged() throws Exception
   {
      loginAs(VIEWER);
      List<QRecord> settings = new InsertAction().execute(new InsertInput(AlertsNotificationPreference.TABLE_NAME).withInputSource(QInputSource.USER).withRecords(List.of(
         new QRecord().withValue("category", "JOB").withValue("inAppMuted", "yes"),
         new QRecord().withValue("category", "SECURITY").withValue("inAppMuted", "TRUE"),
         new QRecord().withValue("category", "security").withValue("inAppMuted", "true"),
         new QRecord().withValue("category", "RELEASE").withValue("inAppMuted", "NO")))).getRecords();
      assertThat(settings.get(0).getErrors()).isEmpty();
      assertThat(settings.get(1).getErrors()).isNotEmpty();
      assertThat(settings.get(2).getErrors()).isNotEmpty();
      assertThat(settings.get(3).getErrors()).isEmpty();
      assertThat(rows(AlertsNotificationPreference.TABLE_NAME, VIEWER)).extracting(row -> row.getValueString("category") + "=" + row.getValueBoolean("inAppMuted")).containsExactlyInAnyOrder("JOB=true", "RELEASE=false");

      loginAs(ADMIN);
      List<QRecord> subscriptions = new InsertAction().execute(new InsertInput(AlertsSubscription.TABLE_NAME).withInputSource(QInputSource.USER).withRecords(List.of(
         new QRecord().withValue("scopeType", "ALL"),
         new QRecord().withValue("scopeType", "ALL").withValue("subscriberType", "user"),
         new QRecord().withValue("scopeType", "ALL").withValue("subscriberType", "USER")))).getRecords();
      assertThat(subscriptions.get(0).getErrors()).isEmpty();
      assertThat(subscriptions.get(1).getErrors()).isNotEmpty();
      assertThat(subscriptions.get(2).getErrors()).isEmpty();
      assertThat(all(AlertsSubscription.TABLE_NAME)).extracting(row -> row.getValueString("subscriberType") + " " + row.getValueString("userId")).containsExactly("USER " + ADMIN, "USER " + ADMIN);

      loginAs(MANAGER);
      List<QRecord> mutes = new InsertAction().execute(new InsertInput(AlertsMute.TABLE_NAME).withInputSource(QInputSource.USER).withRecords(List.of(
         mute("One", "SILENCE_NOTIFICATIONS"), mute("Two", "SUPPRESS_ALERTS"), mute("Three", "suppress_alerts"), mute("Four", null)))).getRecords();
      assertThat(mutes.get(0).getErrors()).isEmpty();
      assertThat(mutes.get(1).getErrors()).isNotEmpty();
      assertThat(mutes.get(2).getErrors()).isNotEmpty();
      assertThat(mutes.get(3).getErrors()).isEmpty();
      assertThat(all(AlertsMute.TABLE_NAME)).extracting(row -> row.getValueString("name") + " " + row.getValueString("effect")).containsExactlyInAnyOrder("One SILENCE_NOTIFICATIONS", "Four SILENCE_NOTIFICATIONS");
   }



   /*******************************************************************************
    ** A mute record for an insert.
    *******************************************************************************/
   private static QRecord mute(String name, String effect)
   {
      QRecord record = new QRecord().withValue("name", name).withValue("scopeType", "ALL").withValue("startsAt", "2026-10-12T11:00:00Z").withValue("endsAt", "2026-10-12T13:00:00Z");
      return (effect == null ? record : record.withValue("effect", effect));
   }



   /*******************************************************************************
    ** The values of a create that names no user, per table.
    *******************************************************************************/
   private static Map<String, Object> ownValues(String table)
   {
      return switch(table)
      {
         case AlertsSubscription.TABLE_NAME -> Map.of("scopeType", "ALL", "minSeverity", "ERROR");
         case AlertsUserPreference.TABLE_NAME -> Map.of("userLabel", "A person", "emailEnabled", false);
         default -> Map.of("category", "JOB", "emailMode", "IMMEDIATE");
      };
   }



   /*******************************************************************************
    ** A copy of a map with one more entry.
    *******************************************************************************/
   private static Map<String, Object> with(Map<String, Object> map, String key, Object value)
   {
      Map<String, Object> copy = new LinkedHashMap<>(map);
      copy.put(key, value);
      return (copy);
   }



   /*******************************************************************************
    ** A table's rows for one user, as stored (read as the system).
    *******************************************************************************/
   private List<QRecord> rows(String table, String userId) throws Exception
   {
      return (where(table, AlertsDb.eq("userId", userId)));
   }



   /*******************************************************************************
    ** One row, as stored (read as the system).
    *******************************************************************************/
   private QRecord byId(String table, Integer id) throws Exception
   {
      return (where(table, AlertsDb.eq("id", id)).get(0));
   }



   /*******************************************************************************
    ** Create one record by a route: the UI API, or the legacy route with a
    ** JSON body or with form fields.
    *******************************************************************************/
   private HttpResponse<String> insert(String route, String table, String user, Map<String, Object> body) throws Exception
   {
      return switch(route)
      {
         case "v1" -> json("POST", "/qqq/v1/table/" + table, user, body);
         case "legacy-json" -> json("POST", "/data/" + table, user, body);
         default -> send("POST", "/data/" + table, user, formOf(body));
      };
   }



   /*******************************************************************************
    ** Update one record by a route, the id as written (it is encoded for the
    ** path here): the UI API, or the legacy route with a JSON body (PATCH or
    ** PUT) or with form fields.
    *******************************************************************************/
   private HttpResponse<String> update(String route, String table, String id, String user, Map<String, Object> body) throws Exception
   {
      String path = id.replace("+", "%2B").replace(" ", "%20");
      return switch(route)
      {
         case "v1" -> json("PATCH", "/qqq/v1/table/" + table + "/" + path, user, body);
         case "legacy-json" -> json("PATCH", "/data/" + table + "/" + path, user, body);
         case "legacy-put" -> json("PUT", "/data/" + table + "/" + path, user, body);
         default -> send("PATCH", "/data/" + table + "/" + path, user, formOf(body));
      };
   }



   /*******************************************************************************
    ** Run a table's bulk edit over the process routes (the UI API ones, or the
    ** legacy ones with an empty prefix) for these record ids, setting these
    ** fields, through to its last step. Returns the last answer.
    *******************************************************************************/
   private HttpResponse<String> bulkEdit(String prefix, String table, String user, String recordIds, Map<String, Object> fields) throws Exception
   {
      String              process = table + ".bulkEdit";
      String              enabled = String.join(",", fields.keySet());
      Map<String, Object> values  = new LinkedHashMap<>(fields);
      values.put("bulkEditEnabledFields", enabled);
      String form = "stepTimeoutMillis=60000&recordsParam=recordIds&recordIds=" + encode(recordIds) + "&bulkEditEnabledFields=" + encode(enabled) + "&" + formOf(fields)
         + "&values=" + encode(JsonUtils.toJson(values));

      return (runProcess(prefix, process, user, form));
   }



   /*******************************************************************************
    ** Run a process over the process routes with one form for every step,
    ** through to its last step. Returns the last answer.
    *******************************************************************************/
   private HttpResponse<String> runProcess(String prefix, String process, String user, String form) throws Exception
   {
      HttpResponse<String> response = send("POST", prefix + "/processes/" + process + "/init", user, form);
      for(int i = 0; i < 6 && response.statusCode() == 200; i++)
      {
         Map<String, Object> state = parse(response);
         Object              next  = state.get("nextStep");
         if(next == null || "result".equals(next) || state.get("processUUID") == null)
         {
            break;
         }
         response = send("POST", prefix + "/processes/" + process + "/" + state.get("processUUID") + "/step/" + next, user, form);
      }
      return (response);
   }



   /*******************************************************************************
    ** Run a table's create-for-a-user action as a user: init, then the form's
    ** step with the user and the row's values. Returns the last answer.
    *******************************************************************************/
   private Map<String, Object> createFor(String actor, String table, String forUserId, Map<String, Object> rowValues) throws Exception
   {
      String               process = AlertsCreateForUser.tablesByProcess().entrySet().stream().filter(entry -> entry.getValue().equals(table)).findFirst().orElseThrow().getKey();
      HttpResponse<String> init    = send("POST", "/qqq/v1/processes/" + process + "/init", actor, "stepTimeoutMillis=60000");
      assertThat(init.statusCode()).as(init.body()).isEqualTo(200);

      Map<String, Object> values = new LinkedHashMap<>(rowValues);
      values.put(AlertsCreateForUser.FIELD_USER, forUserId);
      HttpResponse<String> step = send("POST", "/qqq/v1/processes/" + process + "/" + parse(init).get("processUUID") + "/step/" + AlertsCreateForUser.STEP_INPUT, actor,
         "stepTimeoutMillis=60000&values=" + encode(JsonUtils.toJson(values)));
      assertThat(step.statusCode()).as(step.body()).isEqualTo(200);
      return (parse(step));
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   private static String encode(String value)
   {
      return (URLEncoder.encode(value, StandardCharsets.UTF_8));
   }



   /*******************************************************************************
    ** A body as url-encoded form fields.
    *******************************************************************************/
   private static String formOf(Map<String, Object> body)
   {
      StringBuilder form = new StringBuilder();
      for(Map.Entry<String, Object> entry : body.entrySet())
      {
         form.append(form.isEmpty() ? "" : "&").append(entry.getKey()).append("=").append(entry.getValue() == null ? "" : encode(String.valueOf(entry.getValue())));
      }
      return (form.toString());
   }



   /*******************************************************************************
    ** A request with a JSON body (the table routes).
    *******************************************************************************/
   private HttpResponse<String> json(String method, String path, String user, Map<String, Object> body) throws Exception
   {
      return (raw(method, path, user, JsonUtils.toJson(body)));
   }



   /*******************************************************************************
    ** A request with a JSON body as written (a null or an empty value in it
    ** reaches the server).
    *******************************************************************************/
   private HttpResponse<String> raw(String method, String path, String user, String body) throws Exception
   {
      HttpRequest request = HttpRequest.newBuilder(URI.create(root + path))
         .header("Cookie", "sessionUUID=" + user + "; sessionId=" + user)
         .header("Content-Type", "application/json")
         .method(method, HttpRequest.BodyPublishers.ofString(body))
         .build();
      return (client.send(request, HttpResponse.BodyHandlers.ofString()));
   }



   /*******************************************************************************
    ** A request with an optional url-encoded form body (the process routes and
    ** the legacy table routes).
    *******************************************************************************/
   private HttpResponse<String> send(String method, String path, String user, String form) throws Exception
   {
      HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(root + path)).header("Cookie", "sessionUUID=" + user + "; sessionId=" + user);
      if(form != null)
      {
         builder.header("Content-Type", "application/x-www-form-urlencoded");
      }
      builder.method(method, form == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(form));
      return (client.send(builder.build(), HttpResponse.BodyHandlers.ofString()));
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   @SuppressWarnings("unchecked")
   private static Map<String, Object> parse(HttpResponse<String> response) throws Exception
   {
      return (JsonUtils.toObject(response.body(), Map.class));
   }
}
