/*
 * webtop-mail is a WebTop Service developed by Sonicle S.r.l.
 * Copyright (C) 2014 Sonicle S.r.l.
 *
 * This program is free software; you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License version 3 as published by
 * the Free Software Foundation with the addition of the following permission
 * added to Section 15 as permitted in Section 7(a): FOR ANY PART OF THE COVERED
 * WORK IN WHICH THE COPYRIGHT IS OWNED BY SONICLE, SONICLE DISCLAIMS THE
 * WARRANTY OF NON INFRINGEMENT OF THIRD PARTY RIGHTS.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program; if not, see http://www.gnu.org/licenses or write to
 * the Free Software Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston,
 * MA 02110-1301 USA.
 *
 * You can contact Sonicle S.r.l. at email address sonicle@sonicle.com
 *
 * The interactive user interfaces in modified source and object code versions
 * of this program must display Appropriate Legal Notices, as required under
 * Section 5 of the GNU Affero General Public License version 3.
 *
 * In accordance with Section 7(b) of the GNU Affero General Public License
 * version 3, these Appropriate Legal Notices must retain the display of the
 * "Powered by Sonicle WebTop" logo. If the display of the logo is not reasonably
 * feasible for technical reasons, the Appropriate Legal Notices must display
 * the words "Powered by Sonicle WebTop".
 */
package com.sonicle.webtop.mail;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sonicle.webtop.core.app.ServiceManager;
import com.sonicle.webtop.core.app.WT;
import com.sonicle.webtop.core.app.WebTopApp;
import com.sonicle.webtop.core.app.devicepush.DevicePushEvent;
import com.sonicle.webtop.core.app.devicepush.DevicePushListener;
import com.sonicle.webtop.core.app.devicepush.DevicePushManager;
import com.sonicle.webtop.core.sdk.ServiceMessage;
import com.sonicle.webtop.core.sdk.UserProfileId;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.shiro.SecurityUtils;
import org.apache.shiro.subject.Subject;
import org.apache.shiro.subject.support.SubjectThreadState;
import org.apache.shiro.util.ThreadState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Mail side of the mobile push seam (application-wide singleton). Devices,
 * gateway links and delivery are owned by core's {@link DevicePushManager};
 * this class reacts to the subscriptions of a user's devices:
 * <ul>
 * <li>each device holds a durable SUBSCRIPTION reference on the user's shared
 * MailManager (registry ref prefix {@code m:}), so the per-user machinery —
 * folder caches, IMAP IDLE — stays alive with zero web sessions and zero REST
 * traffic;</li>
 * <li>the user is hooked into the manager's event fan-out: every folder event
 * is translated into a {@link DevicePushEvent} and handed to core.</li>
 * </ul>
 *
 * @author gbulfon
 */
public class MailPushManager implements DevicePushListener {
	private static final Logger logger = LoggerFactory.getLogger(MailPushManager.class);
	private static final MailPushManager INSTANCE = new MailPushManager();
	private static final Gson GSON = new Gson();

	public static MailPushManager getInstance() {
		return INSTANCE;
	}

	// Hard caps on per-event UID/item counts shipped on the wire. Anything
	// larger is omitted, which the mobile client interprets as "do a full
	// folder refresh" — safer than blowing the ~4 KB APNs / FCM payload budget.
	private static final int FLAGS_ITEMS_CAP = 30;
	private static final int MDEL_UIDS_CAP = 200;
	// A new-mail banner delivered long after the fact (gateway outage) is noise
	private static final long RECENT_TTL_MILLIS = 10 * 60 * 1000L;

	private final ConcurrentHashMap<UserProfileId, UserSubscription> subscriptions = new ConcurrentHashMap<>();
	private volatile String serviceId = null;

	//Machinery warm-ups triggered by push subscriptions are THROTTLED through this
	//bounded executor: at gateway boot a resubscribe-all frame can carry hundreds
	//of devices, and the per-manager async warm-up (one thread each, DB settings +
	//identities reads + IMAP connects) exhausted the JDBC pool when they all ran
	//at once. Only WARMUP_CONCURRENCY machineries start concurrently; the rest
	//queue and drain. Web logins do not pass through here (they warm on their own
	//request thread) so interactive latency is unaffected.
	private static final String PROP_PUSH_WARMUP_CONCURRENCY = "webtop.push-gateway.warmup-concurrency";
	private static final int DEFAULT_WARMUP_CONCURRENCY = 2;
	private final Object warmupLock = new Object();
	private ExecutorService warmupExecutor = null;
	//terminal flag: once stopWarmups() ran (module shutdown), a late gateway
	//frame must NOT lazily resurrect the pool — in a stopping context that
	//would pin the dying classloader with daemon threads and queued tasks
	private boolean warmupsStopped = false;

	//The app-launch signal itself (X-WT-App-Launch header, dedupe, debounce,
	//eviction of ALL sessionless-only managers) is CORE-OWNED: it is processed
	//at the auth layer on any service's API call (see core AuthBearer /
	//ServiceManager.onAppLaunch). This module only listens for the evictions
	//to re-attach its durable push state on the fresh mail instance.
	private final ServiceManager.SessionlessEvictionListener evictionListener = new ServiceManager.SessionlessEvictionListener() {
		@Override
		public void onSessionlessManagersEvicted(UserProfileId profileId, java.util.List<String> evictedServiceIds) {
			reattachPushState(profileId, evictedServiceIds);
		}
	};

	private MailPushManager() {}

	/**
	 * Hooks this module into core's device-push seam and app-launch pipeline
	 * (called by the module's BackgroundService, undone at its cleanup).
	 * Devices already known to core are replayed to {@link #onDeviceAdded}.
	 */
	public void register() {
		WT.addSessionlessEvictionListener(evictionListener);
		DevicePushManager.getInstance().addListener(this);
	}

	public void unregister() {
		DevicePushManager.getInstance().removeListener(this);
		WT.removeSessionlessEvictionListener(evictionListener);
	}

	private ExecutorService getWarmupExecutor() {
		synchronized (warmupLock) {
			if (warmupsStopped) return null;
			if (warmupExecutor == null || warmupExecutor.isShutdown()) {
				int concurrency = DEFAULT_WARMUP_CONCURRENCY;
				try {
					concurrency = Integer.parseInt(WebTopApp.getInstanceProperties()
						.getProperty(PROP_PUSH_WARMUP_CONCURRENCY, String.valueOf(DEFAULT_WARMUP_CONCURRENCY)));
				} catch (Throwable t) {
					logger.warn("Invalid {} value, using default {}", PROP_PUSH_WARMUP_CONCURRENCY, DEFAULT_WARMUP_CONCURRENCY);
				}
				if (concurrency < 1) concurrency = 1;
				final AtomicInteger seq = new AtomicInteger(0);
				warmupExecutor = Executors.newFixedThreadPool(concurrency, r -> {
					Thread t = new Thread(r, "mailPushWarmup-" + seq.incrementAndGet());
					t.setDaemon(true);
					return t;
				});
				logger.info("push warm-up executor started (concurrency={})", concurrency);
			}
			return warmupExecutor;
		}
	}

	/**
	 * Stops the warm-up executor, dropping any still-queued warm-ups (their
	 * machineries will lazily start on first real use). Called by the module's
	 * BackgroundService cleanup so pool threads never outlive the webapp.
	 */
	public void stopWarmups() {
		synchronized (warmupLock) {
			warmupsStopped = true;
			if (warmupExecutor != null) {
				warmupExecutor.shutdownNow();
				warmupExecutor = null;
			}
		}
	}

	private void enqueueWarmup(UserProfileId profileId, MailManager mmgr) {
		//capture the caller's Subject NOW (listener callbacks run with the target
		//user's Subject bound, see DevicePushListener) and re-bind it on the pool
		//thread: initAccounts resolves profile data through RunContext/WT, which
		//need it on the running thread
		Subject subject = null;
		try {
			subject = SecurityUtils.getSubject();
		} catch (Throwable t) {
			logger.debug("[{}] no Subject available for queued warm-up", profileId, t);
		}
		final Subject boundSubject = subject;
		try {
			ExecutorService executor = getWarmupExecutor();
			if (executor == null) {
				logger.debug("[{}] warm-up skipped: executor stopped (module shutting down)", profileId);
				return;
			}
			executor.execute(() -> {
				ThreadState threadState = (boundSubject != null) ? new SubjectThreadState(boundSubject) : null;
				if (threadState != null) threadState.bind();
				try {
					//synchronous on purpose: running the warm-up on THIS pool thread
					//is what bounds the number of machineries starting at once
					//(idempotent + shuttingDown-gated inside)
					mmgr.ensureAccountsStarted();
				} catch (Throwable t) {
					logger.error("[{}] queued machinery warm-up failed", profileId, t);
				} finally {
					if (threadState != null) threadState.clear();
				}
			});
		} catch (Throwable t) {
			//executor stopped mid-shutdown: machinery will start on first real use
			logger.debug("[{}] warm-up enqueue rejected", profileId, t);
		}
	}

	/**
	 * A device was registered for a user: acquires the durable subscription ref
	 * on the shared MailManager, kicks the machinery warm-up (async) and hooks
	 * the user into the event fan-out. Idempotent per (user, deviceId).
	 */
	@Override
	public synchronized void onDeviceAdded(UserProfileId profileId, String deviceId) {
		//NB: a re-subscribe of a known device is NOT an app-launch signal.
		//Devices and the gateway re-send subscribe frames for housekeeping
		//(reconnects, periodic token re-registration, gateway-boot
		//resubscribe-all) — none of which mean the app restarted, and rebuilding
		//here would mass-evict managers on every such event (observed in dev:
		//re-subscribes ~30s apart force-rebuilt everything). The app-launch
		//signal is EXCLUSIVELY the app-declared X-WT-App-Launch header,
		//processed at the core auth layer.
		MailManager mmgr = (MailManager)WT.acquireServiceManagerSubscription(getServiceId(), profileId, deviceId);
		if (mmgr == null) {
			logger.error("[{}] push subscribe failed: no shared manager available", profileId);
			return;
		}
		UserSubscription us = subscriptions.computeIfAbsent(profileId, UserSubscription::new);
		us.manager = mmgr;
		mmgr.registerMailEventListener(us); //CopyOnWriteArraySet: re-add is a no-op
		enqueueWarmup(profileId, mmgr); //throttled: see warm-up executor above
	}

	/**
	 * Core evicted the profile's sessionless-only managers (app-launch signal,
	 * arriving on any service's API call). If MAIL was among them, the old
	 * holder's m: refs and fan-out listener died with it: re-acquire the
	 * subscription refs of ALL the user's devices, re-hook the listener on the
	 * fresh instance and kick the throttled machinery warm-up. No-push users
	 * need nothing here — their fresh instance materializes and warms on the
	 * app's own (access-token authenticated) next call; resolving it on THIS
	 * thread could yield a throwaway (non-app auth) whose warm-up would leak
	 * an IMAP stack.
	 */
	private void reattachPushState(UserProfileId profileId, java.util.List<String> evictedServiceIds) {
		String sid = getServiceId();
		if (!evictedServiceIds.contains(sid)) return; //mail was young or absent: refs still valid
		UserSubscription us = subscriptions.get(profileId);
		if (us == null) return;
		Set<String> deviceIds = DevicePushManager.getInstance().getDeviceIds(profileId);
		if (deviceIds.isEmpty()) return;
		synchronized (this) {
			MailManager fresh = null;
			for (String devId : deviceIds) {
				MailManager m = (MailManager)WT.acquireServiceManagerSubscription(sid, profileId, devId);
				if (m != null) fresh = m;
			}
			if (fresh != null) {
				us.manager = fresh;
				fresh.registerMailEventListener(us);
				enqueueWarmup(profileId, fresh);
				logger.trace("[{}] push state re-attached on rebuilt manager ({} devices)", profileId, deviceIds.size());
			}
		}
	}

	/**
	 * A device was unregistered; when it was the user's last one, unhooks the
	 * user from the fan-out. Releasing the subscription ref lets the idle
	 * sweeper reclaim the machinery once no other refs remain. Safe for a
	 * device that was never (or no longer is) subscribed.
	 */
	@Override
	public synchronized void onDeviceRemoved(UserProfileId profileId, String deviceId, boolean lastDevice) {
		if (lastDevice) {
			UserSubscription us = subscriptions.remove(profileId);
			if (us != null) {
				MailManager mmgr = us.manager;
				if (mmgr != null) mmgr.unregisterMailEventListener(us);
			}
		}
		WT.releaseServiceManagerSubscription(getServiceId(), profileId, deviceId);
		if (lastDevice) {
			//the app world logged out everywhere: free the machinery (IMAP idle
			//stacks, stores) NOW instead of holding it through the idle grace —
			//symmetric to web logout tearing down the session-private manager.
			//Straggler-safe (evictNow contract): in-flight REST finishes on the
			//orphan; any later call lazily rebuilds a fresh instance.
			if (WT.evictSharedManager(getServiceId(), profileId)) {
				logger.trace("[{}] last push device gone: mail app-manager evicted immediately", profileId);
			}
		}
	}

	private String getServiceId() {
		String sid = serviceId;
		if (sid == null) serviceId = sid = WT.findServiceId(Service.class);
		return sid;
	}

	/**
	 * Per-user fan-out hook: hands every event to core. Runs on idle/scan
	 * threads — never throws.
	 */
	private class UserSubscription implements MailEventListener {
		final UserProfileId profileId;
		volatile MailManager manager;

		UserSubscription(UserProfileId profileId) {
			this.profileId = profileId;
		}

		@Override
		public void onMailEvent(String accountId, String foldername, MailEventType type, ServiceMessage msg) {
			try {
				WT.pushToDevices(profileId, toDevicePushEvent(accountId, foldername, type, msg));
			} catch (Throwable t) {
				logger.error("[{}] push error", profileId, t);
			}
		}
	}

	/**
	 * Every event is forwarded: the gateway needs per-folder counts to keep
	 * in-app unseen indicators live, and is the one authority on what turns
	 * into a user-visible push versus a data-only update.
	 * Field names and order are the wire contract with the gateway and the
	 * mobile apps.
	 */
	private DevicePushEvent toDevicePushEvent(String accountId, String foldername, MailEventType type, ServiceMessage msg) {
		final DevicePushEvent event;
		switch (type) {
			case UNREAD:
				//cumulative: only the latest count per folder matters
				event = new DevicePushEvent(getServiceId(), type.name(), DevicePushEvent.DeliveryClass.STATE);
				break;
			case RECENT:
				//the only type producing a user-visible notification
				event = new DevicePushEvent(getServiceId(), type.name(), DevicePushEvent.DeliveryClass.ALERT).ttl(RECENT_TTL_MILLIS);
				break;
			default:
				//FLAGS, MDEL: without their detail the client refreshes the folder
				event = new DevicePushEvent(getServiceId(), type.name(), DevicePushEvent.DeliveryClass.DELTA).degradeDrops("items", "uids");
		}
		event.coalesceKey(accountId + "|" + foldername);

		JsonObject payload = null;
		try {
			Object po = (msg != null) ? msg.getPayload() : null;
			JsonElement el = (po != null) ? GSON.toJsonTree(po) : null;
			if (el != null && el.isJsonObject()) payload = el.getAsJsonObject();
		} catch (Throwable t) {
			logger.debug("could not read payload of {}", type, t);
		}

		event.field("accountId", accountId);
		event.field("folder", foldername);
		event.field("type", type.name());
		event.field("count", extractCount(type, payload));
		JsonObject alert = extractAlert(type, payload);
		if (alert != null) event.field("alert", alert);
		JsonArray items = extractItems(type, payload);
		if (items != null) event.field("items", items);
		JsonArray uids = extractUids(type, payload);
		if (uids != null) event.field("uids", uids);
		JsonObject openTo = extractOpenTo(type, foldername, payload);
		if (openTo != null) event.field("openTo", openTo);
		return event;
	}

	/**
	 * The folder unread count, for UNREAD only: null for RECENT (banner event;
	 * the count comes from the following UNREAD dispatch), FLAGS and MDEL.
	 */
	private Integer extractCount(MailEventType type, JsonObject payload) {
		if (type != MailEventType.UNREAD || payload == null) return null;
		JsonElement u = payload.get("unread");
		if (u == null || !u.isJsonPrimitive() || !u.getAsJsonPrimitive().isNumber()) return null;
		return u.getAsInt();
	}

	/**
	 * FLAGS payload: JsFlagsChangedMessage.items — a list of per-UID flag
	 * snapshots the mobile client can apply in place without refetching.
	 * A list larger than {@link #FLAGS_ITEMS_CAP} is dropped entirely: the
	 * client interprets a missing items array as "unknown scope — refresh".
	 * A null items on the source (server-side bulk operation) is the same
	 * refresh signal.
	 */
	private JsonArray extractItems(MailEventType type, JsonObject payload) {
		if (type != MailEventType.FLAGS || payload == null) return null;
		JsonElement itemsEl = payload.get("items");
		if (itemsEl == null || !itemsEl.isJsonArray()) return null;
		JsonArray arr = itemsEl.getAsJsonArray();
		if (arr.size() > FLAGS_ITEMS_CAP) return null;
		JsonArray out = new JsonArray();
		for (JsonElement e : arr) {
			if (e.isJsonObject()) out.add(e.getAsJsonObject());
		}
		return out;
	}

	/**
	 * MDEL payload: JsMessagesDeletedMessage.uids — a list of removed UIDs.
	 * Capped at {@link #MDEL_UIDS_CAP}; larger deletions drop through as
	 * "refresh" for the same reason as {@link #extractItems}.
	 */
	private JsonArray extractUids(MailEventType type, JsonObject payload) {
		if (type != MailEventType.MDEL || payload == null) return null;
		JsonElement uidsEl = payload.get("uids");
		if (uidsEl == null || !uidsEl.isJsonArray()) return null;
		JsonArray arr = uidsEl.getAsJsonArray();
		if (arr.size() > MDEL_UIDS_CAP) return null;
		JsonArray out = new JsonArray();
		for (JsonElement e : arr) {
			if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) out.add(e.getAsLong());
		}
		return out;
	}

	/**
	 * Routing hint for a tappable notification: which folder + UID the mobile
	 * client should open when the user taps the banner. Only meaningful for
	 * RECENT. Null without a UID: the client then falls back to the folder list.
	 */
	private JsonObject extractOpenTo(MailEventType type, String foldername, JsonObject payload) {
		if (type != MailEventType.RECENT || payload == null) return null;
		JsonElement u = payload.get("uid");
		if (u == null || !u.isJsonPrimitive() || !u.getAsJsonPrimitive().isNumber()) return null;
		long uid = u.getAsLong();
		if (uid < 0) return null;
		JsonObject out = new JsonObject();
		out.addProperty("folder", foldername);
		out.addProperty("uid", uid);
		return out;
	}

	/**
	 * For RECENT events, a banner alert (title=subject, body=from). Null for
	 * everything else, so the gateway sends a silent update.
	 */
	private JsonObject extractAlert(MailEventType type, JsonObject payload) {
		if (type != MailEventType.RECENT || payload == null) return null;
		String from = payload.has("from") && payload.get("from").isJsonPrimitive() ? payload.get("from").getAsString() : "";
		String subject = payload.has("subject") && payload.get("subject").isJsonPrimitive() ? payload.get("subject").getAsString() : "";
		JsonObject alert = new JsonObject();
		alert.addProperty("title", subject);
		alert.addProperty("body", from);
		return alert;
	}
	
}
