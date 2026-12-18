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

package com.kingsrook.qbits.alerts.delivery;


import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.kingsrook.qbits.alerts.home.HomeHtml;
import com.kingsrook.qbits.alerts.model.AlertsAlert;
import com.kingsrook.qbits.alerts.model.AlertsPossibleValues.DeliveryKind;
import com.kingsrook.qqq.backend.core.alerts.AlertSeverity;
import com.kingsrook.qqq.backend.core.alerts.DetailLevel;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.utils.StringUtils;


/*******************************************************************************
 ** Renders alerts into a message for an external channel, from fixed
 ** templates (producers supply only data), at a detail level (design 7.4):
 ** - MINIMAL: severity, type label, group, title, age and one link;
 ** - STANDARD: adds the summary and the counts;
 ** - FULL: adds the details.
 ** The level is the lower of the channel's and the type's ceiling. Every
 ** string except the generated link goes through AlertRedactor.
 *******************************************************************************/
public final class AlertMessageRenderer
{

   /*******************************************************************************
    ** What the renderer knows about one alert.
    **
    ** @param alert      the alerts_alert row
    ** @param typeLabel  its type's label
    ** @param groupLabel its group's label
    ** @param level      the effective detail level for this channel
    *******************************************************************************/
   public record Item(QRecord alert, String typeLabel, String groupLabel, DetailLevel level)
   {
   }



   /*******************************************************************************
    ** Rendering only.
    *******************************************************************************/
   private AlertMessageRenderer()
   {
   }



   /*******************************************************************************
    ** One message for one or more alerts.
    *******************************************************************************/
   public static AlertMessage render(List<Item> items, DeliveryKind kind, String publicBaseUrl, Instant now)
   {
      AlertSeverity highest  = AlertSeverity.INFO;
      List<Integer> alertIds = new ArrayList<>();
      for(Item item : items)
      {
         AlertSeverity severity = AlertSeverity.fromLabel(item.alert().getValueString("severity"), AlertSeverity.WARNING);
         if(severity.compareTo(highest) > 0)
         {
            highest = severity;
         }
         alertIds.add(item.alert().getValueInteger("id"));
      }

      String base   = StringUtils.hasContent(publicBaseUrl) ? publicBaseUrl.replaceAll("/+$", "") : "";
      String prefix = kind == DeliveryKind.TEST ? "TEST: " : "";
      String subject;
      String link;
      if(items.size() == 1)
      {
         QRecord alert = items.get(0).alert();
         String  state = kind == DeliveryKind.RESOLVED ? "RESOLVED" : AlertSeverity.fromLabel(alert.getValueString("severity"), AlertSeverity.WARNING).name();
         subject = prefix + "[" + state + "] " + AlertRedactor.redact(alert.getValueString("title"));
         link = base + "/app/" + AlertsAlert.TABLE_NAME + "/" + alert.getValue("id");
      }
      else
      {
         String group = commonGroup(items);
         subject = prefix + items.size() + (kind == DeliveryKind.RESOLVED ? " alerts resolved" : " new alerts") + (group == null ? "" : " in " + group);
         link = base + "/app/" + AlertsAlert.TABLE_NAME;
      }

      StringBuilder text = new StringBuilder();
      StringBuilder html = new StringBuilder("<div style=\"font-family:sans-serif;font-size:14px;line-height:1.5\">");
      if(kind == DeliveryKind.TEST)
      {
         text.append("This is a test notification from Alerts.\n\n");
         html.append("<p><strong>This is a test notification from Alerts.</strong></p>");
      }
      for(Item item : items)
      {
         QRecord     alert = item.alert();
         DetailLevel level = item.level() == null ? DetailLevel.MINIMAL : item.level();
         String      line  = "[" + alert.getValueString("severity") + "] " + safe(item.typeLabel()) + (item.groupLabel() == null ? "" : " / " + safe(item.groupLabel()))
            + ": " + safe(alert.getValueString("title")) + " (" + age(alert.getValueInstant("firstRaisedAt"), now) + ")";
         text.append(line).append('\n');
         html.append("<p><strong>").append(HomeHtml.escape(line)).append("</strong>");

         if(level.compareTo(DetailLevel.STANDARD) >= 0)
         {
            if(StringUtils.hasContent(alert.getValueString("summary")))
            {
               text.append(safe(alert.getValueString("summary"))).append('\n');
               html.append("<br>").append(HomeHtml.escape(safe(alert.getValueString("summary"))));
            }
            Integer count = alert.getValueInteger("itemCount");
            if(count != null)
            {
               text.append(count == 1 ? "1 record" : count + " records").append('\n');
               html.append("<br>").append(count == 1 ? "1 record" : count + " records");
            }
         }
         if(level == DetailLevel.FULL && StringUtils.hasContent(alert.getValueString("details")))
         {
            text.append(safe(alert.getValueString("details"))).append('\n');
            html.append("<br><span style=\"white-space:pre-wrap\">").append(HomeHtml.escape(safe(alert.getValueString("details")))).append("</span>");
         }
         html.append("</p>");
         text.append('\n');
      }

      text.append("Open: ").append(link).append("\n\n");
      text.append("Change or stop these emails: ").append(base).append("/app/alerts_subscription\n");
      text.append("Personal data and secrets are removed from alert messages.\n");
      html.append("<p><a href=\"").append(HomeHtml.escape(link)).append("\">Open in Alerts</a></p>");
      html.append("<p style=\"font-size:12px;opacity:.75\"><a href=\"").append(HomeHtml.escape(base + "/app/alerts_subscription")).append("\">Change or stop these emails</a>. ")
         .append("Personal data and secrets are removed from alert messages.</p></div>");

      List<AlertMessage.Entry> entries = new ArrayList<>();
      for(Item item : items)
      {
         QRecord     alert    = item.alert();
         DetailLevel level    = item.level() == null ? DetailLevel.MINIMAL : item.level();
         boolean     standard = level.compareTo(DetailLevel.STANDARD) >= 0;
         Integer     id       = alert.getValueInteger("id");
         entries.add(new AlertMessage.Entry(id, alert.getValueString("alertTypeName"), safe(item.typeLabel()), alert.getValueString("dedupKey"),
            AlertSeverity.fromLabel(alert.getValueString("severity"), AlertSeverity.WARNING).name(),
            kind == DeliveryKind.RESOLVED ? "RESOLVED" : (alert.getValueString("status") == null ? "OPEN" : alert.getValueString("status")),
            safe(alert.getValueString("title")), standard ? AlertRedactor.redact(alert.getValueString("summary")) : null, item.groupLabel(),
            standard ? alert.getValueInteger("itemCount") : null, id == null ? base + "/app/" + AlertsAlert.TABLE_NAME : base + "/app/" + AlertsAlert.TABLE_NAME + "/" + id,
            alert.getValueInstant("firstRaisedAt") == null ? null : alert.getValueInstant("firstRaisedAt").toString(),
            alert.getValueInstant("resolvedAt") == null ? null : alert.getValueInstant("resolvedAt").toString()));
      }
      return (new AlertMessage(subject, text.toString(), html.toString(), highest.name(), kind.name(), alertIds, link, entries));
   }



   /*******************************************************************************
    ** A bounded digest: open alerts by severity, plus new and resolved events
    ** in this window. Every entry has its own link and uses the normal redactor.
    *******************************************************************************/
   public static AlertMessage renderDigest(List<Item> items, String publicBaseUrl, Instant now, String key)
   {
      List<Item> ordered = items.stream().sorted((a, b) -> AlertSeverity.fromLabel(b.alert().getValueString("severity"), AlertSeverity.WARNING)
         .compareTo(AlertSeverity.fromLabel(a.alert().getValueString("severity"), AlertSeverity.WARNING))).toList();
      AlertMessage base = render(ordered, DeliveryKind.DIGEST, publicBaseUrl, now);
      StringBuilder text = new StringBuilder();
      StringBuilder html = new StringBuilder();
      for(String section : List.of("Open alerts by severity", "New since the last digest", "Resolved since the last digest"))
      {
         text.append(section).append('\n');
         html.append("<h3>").append(section).append("</h3>");
         for(int i = 0; i < ordered.size(); i++)
         {
            QRecord alert = ordered.get(i).alert();
            boolean included = switch(section)
            {
               case "Open alerts by severity" -> !"RESOLVED".equals(alert.getValueString("status"));
               case "New since the last digest" -> Boolean.TRUE.equals(alert.getValueBoolean("digestNew"));
               default -> Boolean.TRUE.equals(alert.getValueBoolean("digestResolved"));
            };
            if(included)
            {
               AlertMessage.Entry entry = base.entries().get(i);
               String line = "[" + entry.severity() + "] " + entry.title();
               text.append(line).append(" - [Open alert](").append(entry.link()).append(")\n");
               html.append("<p><a href=\"").append(HomeHtml.escape(entry.link())).append("\">").append(HomeHtml.escape(line)).append("</a></p>");
            }
         }
         text.append('\n');
      }
      return (new AlertMessage("Alert digest: " + items.size() + " alerts", text.toString(), html.toString(), base.severity(), "DIGEST", base.alertIds(), base.link(), base.entries(), key));
   }



   /*******************************************************************************
    ** The group all items share, or null.
    *******************************************************************************/
   private static String commonGroup(List<Item> items)
   {
      String group = items.get(0).groupLabel();
      for(Item item : items)
      {
         if(group == null || !group.equals(item.groupLabel()))
         {
            return (null);
         }
      }
      return (group);
   }



   /*******************************************************************************
    ** Redacted text (null is empty).
    *******************************************************************************/
   private static String safe(String text)
   {
      return (text == null ? "" : AlertRedactor.redact(text));
   }



   /*******************************************************************************
    ** "3 h", "12 min", "2 d".
    *******************************************************************************/
   public static String age(Instant since, Instant now)
   {
      if(since == null || now == null)
      {
         return ("now");
      }
      Duration duration = Duration.between(since, now);
      if(duration.isNegative() || duration.toMinutes() < 1)
      {
         return ("just now");
      }
      if(duration.toMinutes() < 60)
      {
         return (duration.toMinutes() + " min");
      }
      if(duration.toHours() < 48)
      {
         return (duration.toHours() + " h");
      }
      return (duration.toDays() + " d");
   }



   /*******************************************************************************
    ** Labels by id, for items (helper for callers that cache them).
    *******************************************************************************/
   public static String label(Map<Integer, String> labels, Integer id)
   {
      return (id == null ? null : labels.get(id));
   }
}
