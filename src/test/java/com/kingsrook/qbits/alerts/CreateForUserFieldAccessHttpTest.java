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
import com.kingsrook.qbits.alerts.model.AlertsSubscription;
import com.kingsrook.qbits.alerts.processes.AlertsCreateForUser;
import com.kingsrook.qqq.backend.core.instances.AbstractQQQApplication;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.model.metadata.QInstance;
import com.kingsrook.qqq.backend.core.model.metadata.code.QCodeReference;
import com.kingsrook.qqq.backend.core.model.metadata.security.FieldSecurityLock;
import com.kingsrook.qqq.backend.core.model.metadata.security.QSecurityKeyType;
import com.kingsrook.qqq.backend.core.utils.JsonUtils;
import com.kingsrook.qqq.middleware.javalin.QApplicationJavalinServer;
import com.kingsrook.qqq.middleware.javalin.specs.v1.MiddlewareVersionV1;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;


/*******************************************************************************
 ** The create-for-a-user action and a host's field access policy, over real
 ** HTTP (the QQQ UI API process routes on a strict server). The action writes
 ** the row as the qbit's own write, which QQQ does not hold to the field
 ** policies, so the action holds the admin to them: a field the admin's
 ** session may not write is not written through the action either.
 **
 ** The host here locks one field of a subscription (What it applies to, the
 ** scope value) to a security key no test user holds.
 *******************************************************************************/
class CreateForUserFieldAccessHttpTest extends BaseAlertsTest
{
   private static final String OTHER      = "viewer-2";
   private static final String KEY_TYPE   = "hostFieldKey";
   private static final String LOCKED     = "scopeValue";

   private QApplicationJavalinServer server;
   private String                    base;
   private final HttpClient          client = HttpClient.newHttpClient();



   /*******************************************************************************
    ** A host's field lock on a subscription field.
    *******************************************************************************/
   @Override
   protected void customizeInstance(QInstance qInstance)
   {
      qInstance.addSecurityKeyType(new QSecurityKeyType().withName(KEY_TYPE));
      qInstance.getTable(AlertsSubscription.TABLE_NAME).getField(LOCKED).withFieldSecurityLock(new FieldSecurityLock()
         .withSecurityKeyType(KEY_TYPE).withDefaultBehavior(FieldSecurityLock.Behavior.DENY).withOverrideValues(List.of("holder")));
   }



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
    ** The action writes only fields the admin may write: with a value for the
    ** locked field it is refused and stores nothing; without it the row is
    ** created, the locked field left empty.
    *******************************************************************************/
   @Test
   void theActionWritesOnlyFieldsTheAdminMayWrite() throws Exception
   {
      String table = AlertsSubscription.TABLE_NAME;

      HttpResponse<String> refused = createFor(Map.of("scopeType", "ALL", "minSeverity", "ERROR", LOCKED, "everything"));
      assertThat(refused.statusCode() >= 400 || "ERROR".equals(parse(refused).get("type"))).as(refused.body()).isTrue();
      assertThat(all(table)).as(refused.body()).isEmpty();

      HttpResponse<String> created = createFor(Map.of("scopeType", "ALL", "minSeverity", "ERROR"));
      assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
      assertThat(parse(created).get("type")).as(created.body()).isEqualTo("COMPLETE");
      List<QRecord> rows = where(table, AlertsDb.eq("userId", OTHER));
      assertThat(rows).hasSize(1);
      assertThat(rows.get(0).getValue(LOCKED)).isNull();
      assertThat(rows.get(0).getValueString("minSeverity")).isEqualTo("ERROR");
   }



   /*******************************************************************************
    ** Run the subscribe-a-user action as the admin for the other user: init,
    ** then the form's step with these values. Returns the step's answer.
    *******************************************************************************/
   private HttpResponse<String> createFor(Map<String, Object> rowValues) throws Exception
   {
      String               process = AlertsCreateForUser.SUBSCRIBE_USER;
      HttpResponse<String> init    = send("/processes/" + process + "/init", "stepTimeoutMillis=60000");
      assertThat(init.statusCode()).as(init.body()).isEqualTo(200);

      Map<String, Object> values = new LinkedHashMap<>(rowValues);
      values.put(AlertsCreateForUser.FIELD_USER, OTHER);
      return (send("/processes/" + process + "/" + parse(init).get("processUUID") + "/step/" + AlertsCreateForUser.STEP_INPUT,
         "stepTimeoutMillis=60000&values=" + URLEncoder.encode(JsonUtils.toJson(values), StandardCharsets.UTF_8)));
   }



   /*******************************************************************************
    ** A POST with a url-encoded form body, as the admin.
    *******************************************************************************/
   private HttpResponse<String> send(String path, String form) throws Exception
   {
      HttpRequest request = HttpRequest.newBuilder(URI.create(base + path)).header("Cookie", "sessionUUID=" + ADMIN)
         .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build();
      return (client.send(request, HttpResponse.BodyHandlers.ofString()));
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
