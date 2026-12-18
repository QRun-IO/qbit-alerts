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


import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import com.kingsrook.qbits.alerts.AlertsRuntime;
import com.kingsrook.qbits.alerts.model.AlertsPossibleValues.Resolution;
import com.kingsrook.qqq.backend.core.alerts.AlertResolution;
import com.kingsrook.qqq.backend.core.alerts.AlertSeverity;
import com.kingsrook.qqq.backend.core.alerts.AlertSignal;
import com.kingsrook.qqq.backend.core.alerts.AlertSinkInterface;
import com.kingsrook.qqq.backend.core.alerts.NotificationSignal;
import com.kingsrook.qqq.backend.core.logging.QLogger;
import com.kingsrook.qqq.backend.core.utils.StringUtils;
import static com.kingsrook.qqq.backend.core.logging.LogUtils.logPair;


/*******************************************************************************
 ** The qbit's sink (design section 3.2): producers' signals go into a bounded
 ** in-memory queue drained by a virtual thread into the alerts tables, so a
 ** producer never waits on the database. If the queue overflows, the signal
 ** is dropped and counted and alerts.sink.overflow is raised once; when the
 ** queue has stayed below half full for a minute the drain thread resolves
 ** it, so a later overflow raises it again; past 1,000
 ** signals a minute for one type, signals are counted, not stored, and
 ** alerts.producer.flood is raised (section 7.5).
 **
 ** The queue is drained in batches (process), so a burst costs fewer
 ** statements than the same signals one at a time.
 **
 ** With synchronousSink (tests), signals are processed on the caller's
 ** thread.
 *******************************************************************************/
public class QbitAlertsSink implements AlertSinkInterface
{
   private static final QLogger LOG = QLogger.getLogger(QbitAlertsSink.class);

   public static final String OVERFLOW_TYPE = "alerts.sink.overflow";
   public static final String FLOOD_TYPE    = "alerts.producer.flood";

   /** The overflow alert's dedup key: the key earlier versions used implicitly, so an alert they left open resolves too. */
   public static final String OVERFLOW_DEDUP_KEY = OVERFLOW_TYPE;

   static final int QUEUE_CAPACITY      = 10_000;
   static final int FLOOD_PER_MINUTE    = 1_000;
   static final long POLL_MILLIS        = 200;
   static final long STOP_WAIT_MILLIS   = 10_000;
   static final int MAX_BATCH           = 500;
   static final long OVERFLOW_CLEAR_MILLIS = 60_000;

   private final AlertsRuntime          runtime;
   private final BlockingQueue<Queued>  queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
   private final AtomicBoolean          started = new AtomicBoolean(false);
   private final AtomicBoolean          overflowRaised = new AtomicBoolean(false);
   private final AtomicLong             dropped = new AtomicLong();
   private final Map<String, AtomicInteger> perMinute = new ConcurrentHashMap<>();
   private volatile long                minute = -1;
   private volatile long                drainedSinceMillis = -1;
   private volatile Thread              drainThread;
   private volatile boolean             stopping = false;



   /*******************************************************************************
    ** One queued producer call.
    *******************************************************************************/
   sealed interface Queued permits Raise, Resolve, Beat, Notify
   {
   }



   /*******************************************************************************
    ** A raise.
    **
    ** @param signal the signal
    *******************************************************************************/
   record Raise(AlertSignal signal) implements Queued
   {
   }



   /*******************************************************************************
    ** A resolve.
    **
    ** @param resolution the resolution
    *******************************************************************************/
   record Resolve(AlertResolution resolution) implements Queued
   {
   }



   /*******************************************************************************
    ** A heartbeat.
    **
    ** @param heartbeatKey the key
    ** @param at           when it beat
    *******************************************************************************/
   record Beat(String heartbeatKey, Instant at) implements Queued
   {
   }



   /*******************************************************************************
    ** A notification.
    **
    ** @param signal the signal
    *******************************************************************************/
   record Notify(NotificationSignal signal) implements Queued
   {
   }



   /*******************************************************************************
    ** Constructor
    *******************************************************************************/
   public QbitAlertsSink(AlertsRuntime runtime)
   {
      this.runtime = runtime;
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   @Override
   public void raise(AlertSignal signal)
   {
      if(signal == null || signal.getAlertTypeName() == null)
      {
         return;
      }
      if(signal.getOccurredAt() == null)
      {
         signal.setOccurredAt(runtime.now());
      }
      if(isFlooding(signal.getAlertTypeName()))
      {
         dropped.incrementAndGet();
         return;
      }
      submit(new Raise(signal));
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   @Override
   public void resolve(AlertResolution resolution)
   {
      if(resolution == null || resolution.getAlertTypeName() == null)
      {
         return;
      }
      submit(new Resolve(resolution));
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   @Override
   public void heartbeat(String heartbeatKey, Instant at)
   {
      Instant when = at == null ? runtime.now() : at;
      submit(new Beat(heartbeatKey, when));
   }



   /*******************************************************************************
    ** Queue a notification (it is written and sent by the notification
    ** service on the drain thread).
    *******************************************************************************/
   @Override
   public void notify(NotificationSignal signal)
   {
      if(signal == null)
      {
         return;
      }
      if(signal.getOccurredAt() == null)
      {
         signal.setOccurredAt(runtime.now());
      }
      submit(new Notify(signal));
   }



   /*******************************************************************************
    ** Process everything queued now, on this thread (tests, shutdown).
    *******************************************************************************/
   public void flush()
   {
      List<Queued> batch = new ArrayList<>();
      while(queue.drainTo(batch, MAX_BATCH) > 0)
      {
         process(batch);
         batch.clear();
      }
   }



   /*******************************************************************************
    ** Stop the drain thread. Work it already took off the queue finishes first
    ** (it is not interrupted), then everything still queued is processed here,
    ** so no signal submitted before stop() is lost.
    *******************************************************************************/
   public void stop()
   {
      stopping = true;
      Thread thread = drainThread;
      if(thread != null)
      {
         try
         {
            thread.join(STOP_WAIT_MILLIS);
         }
         catch(InterruptedException e)
         {
            Thread.currentThread().interrupt();
         }

         if(thread.isAlive())
         {
            LOG.warn("The alerts drain thread did not stop in time", logPair("waitMillis", STOP_WAIT_MILLIS));
            thread.interrupt();
         }
      }
      flush();
      drainThread = null;
      started.set(false);
   }



   /*******************************************************************************
    ** Signals dropped (overflow or flood) since startup.
    *******************************************************************************/
   public long getDroppedCount()
   {
      return (dropped.get());
   }



   /*******************************************************************************
    ** Record what was queued, in order, with two savings for a batch (what
    ** producers send all day is resolves for alerts that are not open and
    ** heartbeats, a statement or three each when taken one at a time):
    ** - consecutive resolves are checked against the open alerts in one query,
    **   and only those with an open alert are resolved;
    ** - heartbeats (which nothing else in the batch reads) are written once per
    **   key, after the rest.
    ** A batch of one is recorded exactly as a single call. Never throws.
    *******************************************************************************/
   void process(List<Queued> batch)
   {
      Map<String, Instant> latestBeat = new LinkedHashMap<>();
      Map<String, Integer> beatCount  = new HashMap<>();
      List<Queued>         rest       = new ArrayList<>();
      for(Queued item : batch)
      {
         if(item instanceof Beat beat)
         {
            if(StringUtils.hasContent(beat.heartbeatKey()))
            {
               latestBeat.put(beat.heartbeatKey(), beat.at());
               beatCount.merge(beat.heartbeatKey(), 1, Integer::sum);
            }
         }
         else
         {
            rest.add(item);
         }
      }

      int index = 0;
      while(index < rest.size())
      {
         int end = index;
         while(end < rest.size() && rest.get(end) instanceof Resolve)
         {
            end++;
         }
         if(end - index > 1)
         {
            resolveRun(rest.subList(index, end));
            index = end;
         }
         else
         {
            one(rest.get(index));
            index++;
         }
      }

      if(latestBeat.size() == 1 && beatCount.values().iterator().next() == 1)
      {
         Map.Entry<String, Instant> beat = latestBeat.entrySet().iterator().next();
         one(new Beat(beat.getKey(), beat.getValue()));
      }
      else if(!latestBeat.isEmpty())
      {
         try
         {
            runtime.getEngine().heartbeats(latestBeat, beatCount);
         }
         catch(Exception e)
         {
            LOG.warn("Error recording heartbeats together; recording each", e);
            latestBeat.forEach((key, at) -> one(new Beat(key, at)));
         }
      }
   }



   /*******************************************************************************
    ** Several resolves in a row: one query finds which of them have an open
    ** alert; the others have nothing to resolve.
    *******************************************************************************/
   private void resolveRun(List<Queued> run)
   {
      Set<String> open;
      try
      {
         List<String> keys = new ArrayList<>();
         for(Queued item : run)
         {
            keys.add(openKey(((Resolve) item).resolution()));
         }
         open = runtime.asSystem(() -> runtime.getEngine().openKeys(keys));
      }
      catch(Exception e)
      {
         LOG.warn("Error checking open alerts for queued resolves; resolving each", e);
         run.forEach(this::one);
         return;
      }
      for(Queued item : run)
      {
         if(open.contains(openKey(((Resolve) item).resolution())))
         {
            one(item);
         }
      }
   }



   /*******************************************************************************
    ** The open key a resolution closes (as AlertsEngine.resolve computes it).
    *******************************************************************************/
   private static String openKey(AlertResolution resolution)
   {
      String dedupKey = resolution.getEffectiveDedupKey();
      return (AlertsEngine.openKey(resolution.getAlertTypeName(), StringUtils.hasContent(dedupKey) ? dedupKey : resolution.getAlertTypeName()));
   }



   /*******************************************************************************
    ** Record one queued call; a failure is logged, never thrown.
    *******************************************************************************/
   private void one(Queued item)
   {
      try
      {
         if(item instanceof Raise raise)
         {
            runtime.getEngine().raise(raise.signal());
         }
         else if(item instanceof Resolve resolve)
         {
            runtime.getEngine().resolve(resolve.resolution().getAlertTypeName(), resolve.resolution().getEffectiveDedupKey(), Resolution.PRODUCER, null, resolve.resolution().getNote());
         }
         else if(item instanceof Beat beat)
         {
            runtime.getEngine().heartbeat(beat.heartbeatKey(), beat.at());
         }
         else if(item instanceof Notify notify)
         {
            runtime.getNotifications().notify(notify.signal());
         }
      }
      catch(Exception e)
      {
         LOG.warn("Error recording an alert signal", e);
      }
   }



   /*******************************************************************************
    ** Queue (or, synchronously, record) one producer call.
    *******************************************************************************/
   private void submit(Queued item)
   {
      if(Boolean.TRUE.equals(runtime.getConfig().getSynchronousSink()))
      {
         process(List.of(item));
         return;
      }

      startIfNeeded();
      if(!queue.offer(item))
      {
         dropped.incrementAndGet();
         overflowed();
      }
   }



   /*******************************************************************************
    ** A signal was dropped because the queue is full: raise the overflow alert
    ** (once, until the queue has drained).
    *******************************************************************************/
   void overflowed()
   {
      drainedSinceMillis = -1;
      if(overflowRaised.compareAndSet(false, true))
      {
         LOG.warn("The alerts queue is full; dropping signals", logPair("capacity", QUEUE_CAPACITY));
         runMetaAlert(() -> runtime.getEngine().raise(new AlertSignal(OVERFLOW_TYPE)
            .withDedupKey(OVERFLOW_DEDUP_KEY)
            .withSeverity(AlertSeverity.ERROR)
            .withTitle("Alert signals are being dropped")
            .withSummary("The alerts queue was full, so some signals were not recorded.")));
      }
   }



   /*******************************************************************************
    ** Called by the drain thread: once the overflow alert is raised and the
    ** queue has stayed below half full for OVERFLOW_CLEAR_MILLIS, resolve the
    ** alert and re-arm it, so a later overflow raises it again.
    *******************************************************************************/
   void checkOverflowCleared()
   {
      if(!overflowRaised.get())
      {
         return;
      }
      long now = runtime.now().toEpochMilli();
      if(queue.size() >= QUEUE_CAPACITY / 2)
      {
         drainedSinceMillis = -1;
         return;
      }
      if(drainedSinceMillis < 0)
      {
         drainedSinceMillis = now;
         return;
      }
      if(now - drainedSinceMillis >= OVERFLOW_CLEAR_MILLIS && overflowRaised.compareAndSet(true, false))
      {
         drainedSinceMillis = -1;
         LOG.info("The alerts queue has drained; resolving the overflow alert", logPair("dropped", dropped.get()));
         runMetaAlert(() -> runtime.getEngine().resolve(OVERFLOW_TYPE, OVERFLOW_DEDUP_KEY, Resolution.PRODUCER, null,
            "The queue stayed below half full for " + (OVERFLOW_CLEAR_MILLIS / 1000) + " seconds."));
      }
   }



   /*******************************************************************************
    ** Whether the overflow alert is raised and not yet cleared.
    *******************************************************************************/
   boolean isOverflowRaised()
   {
      return (overflowRaised.get());
   }



   /*******************************************************************************
    ** Record a meta-alert off the producer's thread (on it with synchronousSink).
    *******************************************************************************/
   private void runMetaAlert(EngineWork work)
   {
      if(Boolean.TRUE.equals(runtime.getConfig().getSynchronousSink()))
      {
         safely(work);
      }
      else
      {
         Thread.ofVirtual().start(() -> safely(work));
      }
   }



   /*******************************************************************************
    ** Whether a type is over its per-minute limit (raises the flood alert the
    ** first time it is).
    *******************************************************************************/
   private boolean isFlooding(String alertTypeName)
   {
      long now = runtime.now().getEpochSecond() / 60;
      if(now != minute)
      {
         perMinute.clear();
         minute = now;
      }
      int count = perMinute.computeIfAbsent(alertTypeName, key -> new AtomicInteger()).incrementAndGet();
      if(count == FLOOD_PER_MINUTE + 1 && !FLOOD_TYPE.equals(alertTypeName))
      {
         submit(new Raise(new AlertSignal(FLOOD_TYPE)
            .withDedupKey(alertTypeName)
            .withSeverity(AlertSeverity.WARNING)
            .withTitle("A producer is flooding alert signals")
            .withSummary("More than " + FLOOD_PER_MINUTE + " signals in a minute for one type; the rest were counted, not stored.")
            .withAttribute("alertType", alertTypeName)));
      }
      return (count > FLOOD_PER_MINUTE);
   }



   /*******************************************************************************
    ** Start the drain thread once.
    *******************************************************************************/
   private void startIfNeeded()
   {
      if(started.compareAndSet(false, true))
      {
         stopping = false;
         drainThread = Thread.ofVirtual().name("alerts-sink").start(() ->
         {
            while(!stopping && !Thread.currentThread().isInterrupted())
            {
               try
               {
                  Queued first = queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS);
                  if(first != null)
                  {
                     List<Queued> batch = new ArrayList<>();
                     batch.add(first);
                     queue.drainTo(batch, MAX_BATCH - 1);
                     process(batch);
                  }
                  checkOverflowCleared();
               }
               catch(InterruptedException e)
               {
                  Thread.currentThread().interrupt();
               }
            }
         });
      }
   }



   /*******************************************************************************
    **
    *******************************************************************************/
   private static void safely(EngineWork work)
   {
      try
      {
         work.run();
      }
      catch(Exception e)
      {
         LOG.warn("Error raising an alerts meta-alert", e);
      }
   }



   /*******************************************************************************
    ** Engine work that may throw.
    *******************************************************************************/
   @FunctionalInterface
   interface EngineWork
   {
      /***************************************************************************
       **
       ***************************************************************************/
      void run() throws Exception;
   }
}
