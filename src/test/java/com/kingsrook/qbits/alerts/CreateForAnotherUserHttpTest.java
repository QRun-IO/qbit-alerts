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


import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.kingsrook.qbits.alerts.engine.AlertsDb;
import com.kingsrook.qbits.alerts.model.AlertsNotificationPreference;
import com.kingsrook.qbits.alerts.model.AlertsSubscription;
import com.kingsrook.qbits.alerts.model.AlertsUserPreference;
import com.kingsrook.qbits.alerts.processes.AlertsCreateForUser;
import com.kingsrook.qqq.backend.core.instances.AbstractQQQApplication;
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
 ** Personal rows (a subscription, alert settings, notification settings) and
 ** whose they are, over real HTTP: the QQQ UI API's own table and process
 ** routes on a strict server, MOCK authentication with the sessionUUID cookie
 ** choosing the test user.
 **
 ** The user of a personal row is not an editable field. A person's own create
 ** sends no user and gets theirs. An Alerts admin creates one for someone
 ** else with the table's action, and nobody else can; no save names or
 ** changes the user of a row. These tests hold on a QQQ core that itself
 ** refuses a person's write of a field that is not editable and on one that
 ** does not; where the two answer a refused save differently, the test says
 ** so and checks what is stored.
 *******************************************************************************/
class CreateForAnotherUserHttpTest extends BaseAlertsTest
{
   private static final String OTHER = "viewer-2";

   private static final List<String> TABLES = List.of(AlertsSubscription.TABLE_NAME, AlertsUserPreference.TABLE_NAME, AlertsNotificationPreference.TABLE_NAME);

   private QApplicationJavalinServer server;
   private String                    base;
   private final HttpClient          client = HttpClient.newHttpClient();



   /*******************************************************************************
    **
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
         .withServeLegacyUnversionedMiddlewareAPI(false).withStrictUiApiRoutes(true)
         .withMiddlewareVersionList(List.of(new MiddlewareVersionV1()));
      server.start();
      base = "http://127.0.0.1:" + server.getBoundPort() + "/qqq/v1";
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
    ** The action of each table.
    *******************************************************************************/
   private static String processOf(String table)
   {
      return (AlertsCreateForUser.tablesByProcess().entrySet().stream().filter(entry -> entry.getValue().equals(table)).findFirst().orElseThrow().getKey());
   }



   /*******************************************************************************
    ** A person creates their own row exactly as before: the client sends no
    ** user and the row is theirs. So does an admin.
    *******************************************************************************/
   @Test
   void aPersonCreatesTheirOwnWithoutSendingAUser() throws Exception
   {
      for(String table : TABLES)
      {
         for(String user : List.of(VIEWER, ADMIN))
         {
            HttpResponse<String> created = json("POST", "/table/" + table, user, ownValues(table));
            assertThat(created.statusCode()).as(table + " " + user + ": " + created.body()).isEqualTo(200);
            assertThat(rows(table, user)).as(table + " " + user).hasSize(1);
         }
         assertThat(rows(table, VIEWER).get(0).getValueString("userId")).isEqualTo(VIEWER);
         assertThat(all(table)).as(table + ": one each, nobody else's").hasSize(2);
      }
      assertThat(rows(AlertsSubscription.TABLE_NAME, VIEWER).get(0).getValueString("subscriberType")).isEqualTo("USER");
      assertThat(rows(AlertsSubscription.TABLE_NAME, VIEWER).get(0).getValueString("createdByUserId")).isEqualTo(VIEWER);
      assertThat(rows(AlertsNotificationPreference.TABLE_NAME, VIEWER).get(0).getValueString("emailMode")).isEqualTo("IMMEDIATE");
   }



   /*******************************************************************************
    ** An admin creates each kind of row for another user with the table's
    ** action: the row is that user's, carries what the admin filled in and the
    ** table's defaults for the rest, and (a subscription) records the admin as
    ** its creator. The user it was made for sees it; another user does not.
    *******************************************************************************/
   @Test
   void anAdminCreatesForAnotherUserWithTheAction() throws Exception
   {
      Map<String, Object> subscription = createFor(ADMIN, AlertsSubscription.TABLE_NAME, " " + OTHER + " ", Map.of("scopeType", "ALL", "minSeverity", "CRITICAL", "enabled", "false"));
      assertThat(subscription.get("type")).as(String.valueOf(subscription)).isEqualTo("COMPLETE");
      QRecord stored = rows(AlertsSubscription.TABLE_NAME, OTHER).get(0);
      assertThat(String.valueOf(values(subscription).get(AlertsCreateForUser.RESULT_MESSAGE))).isEqualTo("Created subscription " + stored.getValue("id") + " for " + OTHER + ".");
      assertThat(stored.getValueString("subscriberType")).isEqualTo("USER");
      assertThat(stored.getValueString("minSeverity")).isEqualTo("CRITICAL");
      assertThat(stored.getValueBoolean("enabled")).isFalse();
      assertThat(stored.getValueString("deliveryMode")).as("a field left alone takes the table's default").isEqualTo("IMMEDIATE");
      assertThat(stored.getValueString("createdByUserId")).as("who created it").isEqualTo(ADMIN);

      Map<String, Object> settings = createFor(ADMIN, AlertsUserPreference.TABLE_NAME, OTHER, Map.of("userLabel", "Another person", "emailEnabled", false, "digestHour", 9));
      assertThat(settings.get("type")).as(String.valueOf(settings)).isEqualTo("COMPLETE");
      stored = rows(AlertsUserPreference.TABLE_NAME, OTHER).get(0);
      assertThat(stored.getValueString("userLabel")).isEqualTo("Another person");
      assertThat(stored.getValueBoolean("emailEnabled")).isFalse();
      assertThat(stored.getValueInteger("digestHour")).isEqualTo(9);
      assertThat(stored.getValueBoolean("inAppEnabled")).isTrue();

      Map<String, Object> category = createFor(ADMIN, AlertsNotificationPreference.TABLE_NAME, OTHER, Map.of("category", "JOB", "emailMode", "IMMEDIATE"));
      assertThat(category.get("type")).as(String.valueOf(category)).isEqualTo("COMPLETE");
      stored = rows(AlertsNotificationPreference.TABLE_NAME, OTHER).get(0);
      assertThat(stored.getValueString("category")).isEqualTo("JOB");
      assertThat(stored.getValueString("emailMode")).isEqualTo("IMMEDIATE");

      for(String table : TABLES)
      {
         Object id = rows(table, OTHER).get(0).getValue("id");
         assertThat(all(table)).as(table + ": nothing for the admin, nothing twice").hasSize(1);
         assertThat(send("GET", "/table/" + table + "/" + id, OTHER, null).statusCode()).as(table + ": the user it is for").isEqualTo(200);
         assertThat(send("GET", "/table/" + table + "/" + id, VIEWER, null).statusCode()).as(table + ": another user").isEqualTo(404);
      }

      ///////////////////////////////////////////////////////////////////////
      // the table's own rules still decide: one settings row per user,   //
      // security notices can't be muted, a user is required               //
      ///////////////////////////////////////////////////////////////////////
      Map<String, Object> again = createFor(ADMIN, AlertsUserPreference.TABLE_NAME, OTHER, Map.of("userLabel", "Twice"));
      assertThat(again.get("type")).as(String.valueOf(again)).isEqualTo("ERROR");
      Map<String, Object> muted = createFor(ADMIN, AlertsNotificationPreference.TABLE_NAME, OTHER, Map.of("category", "SECURITY", "inAppMuted", true));
      assertThat(muted.get("type")).as(String.valueOf(muted)).isEqualTo("ERROR");
      assertThat(String.valueOf(muted.get("error"))).contains("Security notices can't be muted");
      Map<String, Object> nobody = createFor(ADMIN, AlertsSubscription.TABLE_NAME, "  ", Map.of("scopeType", "ALL"));
      assertThat(nobody.get("type")).as(String.valueOf(nobody)).isEqualTo("ERROR");
      assertThat(String.valueOf(nobody.get("error"))).contains("Enter the id of the user");
      Map<String, Object> notANumber = createFor(ADMIN, AlertsUserPreference.TABLE_NAME, "viewer-3", Map.of("digestHour", "noon"));
      assertThat(notANumber.get("type")).as(String.valueOf(notANumber)).isEqualTo("ERROR");
      for(String table : TABLES)
      {
         assertThat(all(table)).as(table + ": the refused ones wrote nothing").hasSize(1);
      }
   }



   /*******************************************************************************
    ** Nobody but an admin creates a row for someone else: the action answers
    ** 403 to everyone else, and a create through the table that names another
    ** user is refused with 400 and stores nothing, not even a row of the
    ** person's own.
    *******************************************************************************/
   @Test
   void nobodyButAnAdminCreatesForSomeoneElse() throws Exception
   {
      for(String table : TABLES)
      {
         for(String user : List.of(VIEWER, MANAGER, "author-1", OUTSIDER, "nobody"))
         {
            HttpResponse<String> init = send("POST", "/processes/" + processOf(table) + "/init", user, "stepTimeoutMillis=60000");
            assertThat(init.statusCode()).as(table + " " + user + ": " + init.body()).isEqualTo(403);
         }

         Map<String, Object> forged = new LinkedHashMap<>(ownValues(table));
         forged.put("userId", OTHER);
         HttpResponse<String> created = json("POST", "/table/" + table, VIEWER, forged);
         assertThat(created.statusCode()).as(table + ": " + created.body()).isEqualTo(400);
         assertThat(all(table)).as(table).isEmpty();
      }
   }



   /*******************************************************************************
    ** A save of some fields of a row is still judged with the stored row: a
    ** person cannot mute security notices in-app by sending only the mute.
    *******************************************************************************/
   @Test
   void aPartialSaveIsJudgedWithTheStoredRow() throws Exception
   {
      String table = AlertsNotificationPreference.TABLE_NAME;
      assertThat(json("POST", "/table/" + table, VIEWER, Map.of("category", "SECURITY", "emailMode", "IMMEDIATE")).statusCode()).isEqualTo(200);
      Integer id = rows(table, VIEWER).get(0).getValueInteger("id");

      HttpResponse<String> muted = json("PATCH", "/table/" + table + "/" + id, VIEWER, Map.of("inAppMuted", true));
      assertThat(muted.statusCode()).as(muted.body()).isGreaterThanOrEqualTo(400);
      assertThat(muted.body()).contains("Security notices can't be muted");
      assertThat(rows(table, VIEWER).get(0).getValueBoolean("inAppMuted")).isFalse();

      HttpResponse<String> emailed = json("PATCH", "/table/" + table + "/" + id, VIEWER, Map.of("emailMode", "OFF"));
      assertThat(emailed.statusCode()).as(emailed.body()).isEqualTo(200);
      assertThat(rows(table, VIEWER).get(0).getValueString("emailMode")).isEqualTo("OFF");
   }



   /*******************************************************************************
    ** Nobody re-points a row to someone else in a save. A person's attempt on
    ** their own row, or on a row that is not theirs, is refused (by the owner
    ** record lock, which an older core answers with a 500, or by a core that
    ** holds a save to the fields that are not editable) and the row is
    ** unchanged.
    *******************************************************************************/
   @Test
   void nobodyRePointsARowInASave() throws Exception
   {
      for(String table : TABLES)
      {
         assertThat(json("POST", "/table/" + table, VIEWER, ownValues(table)).statusCode()).as(table).isEqualTo(200);
         assertThat(createFor(ADMIN, table, OTHER, ownValues(table)).get("type")).as(table).isEqualTo("COMPLETE");
         Integer mine   = rows(table, VIEWER).get(0).getValueInteger("id");
         Integer theirs = rows(table, OTHER).get(0).getValueInteger("id");

         HttpResponse<String> giveAway = json("PATCH", "/table/" + table + "/" + mine, VIEWER, Map.of("userId", OTHER));
         assertThat(giveAway.statusCode()).as(table + ": " + giveAway.body()).isGreaterThanOrEqualTo(400);
         HttpResponse<String> take = json("PATCH", "/table/" + table + "/" + theirs, VIEWER, Map.of("userId", VIEWER));
         assertThat(take.statusCode()).as(table + ": " + take.body()).isGreaterThanOrEqualTo(400);

         assertThat(rows(table, VIEWER)).as(table).extracting(row -> row.getValueInteger("id")).containsExactly(mine);
         assertThat(rows(table, OTHER)).as(table).extracting(row -> row.getValueInteger("id")).containsExactly(theirs);
      }
   }



   /*******************************************************************************
    ** An admin's save does not name or change the user either: that is what
    ** the action is for. Both are answered with 400 and nothing of the save is
    ** stored. A save that sends the stored user back with a change is stored.
    *******************************************************************************/
   @Test
   void anAdminsSaveDoesNotSetTheUser() throws Exception
   {
      for(String table : TABLES)
      {
         Map<String, Object> forAnother = new LinkedHashMap<>(ownValues(table));
         forAnother.put("userId", OTHER);
         HttpResponse<String> created = json("POST", "/table/" + table, ADMIN, forAnother);
         assertThat(created.statusCode()).as(table + ": " + created.body()).isEqualTo(400);
         assertThat(all(table)).as(table).isEmpty();

         assertThat(createFor(ADMIN, table, OTHER, ownValues(table)).get("type")).as(table).isEqualTo("COMPLETE");
         QRecord before = rows(table, OTHER).get(0);
         String  field  = AlertsNotificationPreference.TABLE_NAME.equals(table) ? "emailMinSeverity" : AlertsUserPreference.TABLE_NAME.equals(table) ? "timeZone" : "scopeValue";
         String  value  = AlertsNotificationPreference.TABLE_NAME.equals(table) ? "CRITICAL" : AlertsUserPreference.TABLE_NAME.equals(table) ? "UTC" : "changed";

         HttpResponse<String> rePointed = json("PATCH", "/table/" + table + "/" + before.getValue("id"), ADMIN, Map.of("userId", ADMIN, field, value));
         assertThat(rePointed.statusCode()).as(table + ": " + rePointed.body()).isEqualTo(400);
         QRecord after = rows(table, OTHER).get(0);
         assertThat(after.getValue("id")).as(table).isEqualTo(before.getValue("id"));
         assertThat(after.getValueString(field)).as(table + ": not even the other field is stored").isEqualTo(before.getValueString(field));
         assertThat(rows(table, ADMIN)).as(table).isEmpty();

         HttpResponse<String> sentBack = json("PATCH", "/table/" + table + "/" + before.getValue("id"), ADMIN, Map.of("userId", OTHER, field, value));
         assertThat(sentBack.statusCode()).as(table + ": " + sentBack.body()).isEqualTo(200);
         after = rows(table, OTHER).get(0);
         assertThat(after.getValueString(field)).as(table).isEqualTo(value);
         assertThat(after.getValueString("userId")).as(table).isEqualTo(OTHER);
      }
   }



   /*******************************************************************************
    ** Run a table's action as a user: init (it takes no records), then the
    ** form's step with the user and the row's values. Returns the last answer.
    *******************************************************************************/
   private Map<String, Object> createFor(String actor, String table, String forUserId, Map<String, Object> rowValues) throws Exception
   {
      String               process = processOf(table);
      HttpResponse<String> init    = send("POST", "/processes/" + process + "/init", actor, "stepTimeoutMillis=60000");
      assertThat(init.statusCode()).as(init.body()).isEqualTo(200);
      Map<String, Object> started = parse(init);
      assertThat(started.get("nextStep")).as(init.body()).isEqualTo(AlertsCreateForUser.STEP_INPUT);

      Map<String, Object> values = new LinkedHashMap<>(rowValues);
      values.put(AlertsCreateForUser.FIELD_USER, forUserId);
      HttpResponse<String> step = send("POST", "/processes/" + process + "/" + started.get("processUUID") + "/step/" + AlertsCreateForUser.STEP_INPUT, actor,
         "stepTimeoutMillis=60000&values=" + URLEncoder.encode(JsonUtils.toJson(values), StandardCharsets.UTF_8));
      assertThat(step.statusCode()).as(step.body()).isEqualTo(200);
      return (parse(step));
   }



   /*******************************************************************************
    ** A request with a JSON body (the table routes).
    *******************************************************************************/
   private HttpResponse<String> json(String method, String path, String user, Map<String, Object> body) throws Exception
   {
      HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
         .header("Cookie", "sessionUUID=" + user)
         .header("Content-Type", "application/json")
         .method(method, HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(body)))
         .build();
      return (client.send(request, HttpResponse.BodyHandlers.ofString()));
   }



   /*******************************************************************************
    ** A request with an optional url-encoded form body (the process routes).
    *******************************************************************************/
   private HttpResponse<String> send(String method, String path, String user, String form) throws Exception
   {
      HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path)).header("Cookie", "sessionUUID=" + user);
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



   /*******************************************************************************
    **
    *******************************************************************************/
   @SuppressWarnings("unchecked")
   private static Map<String, Object> values(Map<String, Object> processResponse)
   {
      return ((Map<String, Object>) processResponse.get("values"));
   }



   /*******************************************************************************
    ** A table's rows for one user, as stored (read as the system).
    *******************************************************************************/
   private List<QRecord> rows(String table, String userId) throws Exception
   {
      return (where(table, AlertsDb.eq("userId", userId)));
   }
}
