/*
 * QAuxiliary - An Xposed module for QQ/TIM
 * Copyright (C) 2019-2026 QAuxiliary developers
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 */

package cc.ioctl.hook.msg;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import cc.hicore.QApp.QAppUtils;
import cc.ioctl.util.HookUtils;
import cc.ioctl.util.HostInfo;
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord;
import io.github.qauxv.bridge.AppRuntimeHelper;
import io.github.qauxv.bridge.ntapi.ChatTypeConstants;
import io.github.qauxv.bridge.ntapi.MsgConstants;
import io.github.qauxv.hook.BaseFunctionHook;
import io.github.qauxv.util.Initiator;
import io.github.qauxv.util.LicenseStatus;
import io.github.qauxv.util.QQVersion;
import io.github.qauxv.util.SyncUtils;
import io.github.qauxv.util.xpcompat.XposedHelpers;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import mqq.app.AppRuntime;

/** Draws a frosted-style overlay over recalled NT and legacy message rows without changing the record. */
public final class RecallBubbleBinding {

    private static final String ACTION_MARK = "io.github.qauxv.RECALL_MARK";
    private static final int MAX_MARKERS = 2048;
    // Recall callbacks may run off the UI thread. This bounded set is process-local.
    private static final Set<MessageKey> RECALLED = new LinkedHashSet<>();
    private static volatile RecallBubbleBinding sInstance;

    private final BaseFunctionHook mOwner;
    private final IntSupplier mOpacityPercent;
    // UI thread only. Values must never hold a reference to the View key.
    private final Map<View, BoundBubble> mBoundBubbles = new WeakHashMap<>();

    private RecallBubbleBinding(BaseFunctionHook owner, IntSupplier opacityPercent) {
        mOwner = owner;
        mOpacityPercent = opacityPercent;
    }

    /** Installs the binding adapter in the NT UI process. The opacity supplier returns 0–100. */
    public static synchronized void install(@NonNull BaseFunctionHook owner, @NonNull IntSupplier opacityPercent)
            throws ReflectiveOperationException {
        if (sInstance != null || !SyncUtils.isMainProcess()) {
            return;
        }
        RecallBubbleBinding adapter = new RecallBubbleBinding(owner, opacityPercent);
        if (RevokeMsgHook.usesJavaRecall() && QAppUtils.isQQnt()) {
            adapter.hookBubbleBinding();
        } else {
            adapter.hookLegacyBinding();
        }
        sInstance = adapter;
        SyncUtils.addBroadcastListener((context, intent) -> {
            if (!ACTION_MARK.equals(intent.getAction())) return false;
            String account = currentAccount();
            if (account != null && account.equals(intent.getStringExtra("account"))) {
                remember(createKey(account, intent.getIntExtra("type", 0),
                        intent.getStringExtra("peer"), intent.getLongExtra("seq", 0)));
            }
            return true;
        });
    }

    /**
     * Marks a blocked NT recall, forwarding MSF events to the main process. Use the conversation UID for C2C or the decimal group code for groups.
     * Markers do not survive process restart.
     */
    public static boolean markRecalled(int chatType, @Nullable String peerUid, long msgSeq) {
        return publish(createKey(currentAccount(), chatType, peerUid, msgSeq));
    }

    static void markLegacyRecalled(@Nullable Object record, int chatType, String peer, long seq) {
        MessageKey key = legacyKey(record);
        publish(key != null ? key : createKey(currentAccount(), LEGACY_CHAT_OFFSET + chatType, peer, seq));
    }

    private static boolean publish(@Nullable MessageKey key) {
        if (key == null) return false;
        if (!SyncUtils.isMainProcess()) {
            SyncUtils.sendGenericBroadcast(null, new Intent(ACTION_MARK).putExtra("account", key.account)
                    .putExtra("type", key.chatType).putExtra("peer", key.peer).putExtra("seq", key.seq));
            return true;
        }
        return remember(key);
    }

    private static boolean remember(MessageKey key) {
        if (key == null) {
            return false;
        }
        synchronized (RECALLED) {
            if (!RECALLED.add(key)) {
                return false;
            }
            if (RECALLED.size() > MAX_MARKERS) {
                RECALLED.remove(RECALLED.iterator().next());
            }
        }
        RecallBubbleBinding adapter = sInstance;
        if (adapter != null) {
            // Post even on the UI thread: the host may be in the middle of binding the row.
            SyncUtils.post(() -> adapter.refreshVisibleBubble(key));
        }
        return true;
    }

    private static final int LEGACY_CHAT_OFFSET = 100;

    @Nullable
    private static MessageKey legacyKey(Object record) {
        if (record == null) return null;
        int type = XposedHelpers.getIntField(record, "istroop");
        int msgType = XposedHelpers.getIntField(record, "msgtype");
        if ((type != 0 && type != 1) || msgType == -2030 || msgType == -2031) return null;
        return createKey(currentAccount(), LEGACY_CHAT_OFFSET + type,
                (String) XposedHelpers.getObjectField(record, "frienduin"),
                XposedHelpers.getLongField(record, "shmsgseq"));
    }

    private void hookLegacyBinding() throws ReflectiveOperationException {
        Class<?> holder = Initiator.loadClass("com.tencent.mobileqq.activity.aio.BaseBubbleBuilder");
        Class<?> chatMessage = Initiator.loadClass("com.tencent.mobileqq.data.ChatMessage");
        Method bind = findUniqueMethod(holder, method -> {
            Class<?>[] args = method.getParameterTypes();
            return Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers())
                    && method.getReturnType() == View.class && args.length == 6 && args[0] == int.class
                    && args[1] == int.class && args[2] == chatMessage && args[3] == View.class
                    && args[4] == ViewGroup.class;
        });
        HookUtils.hookAfterAlways(mOwner, bind, 49, param -> {
            if (param.hasThrowable() || !(param.getResult() instanceof View)) return;
            View row = (View) param.getResult();
            clearRow(row);
            if (isEnabled() && chatMessage.isInstance(param.args[2])) {
                bindRow(row, legacyKey(param.args[2]));
            }
        });
    }

    private void clearRow(View row) {
        BoundBubble previous = mBoundBubbles.remove(row);
        if (previous != null) previous.removeMask(row);
    }

    private void bindRow(View row, @Nullable MessageKey key) {
        if (key == null) return;
        BoundBubble bubble = new BoundBubble(key);
        mBoundBubbles.put(row, bubble);
        applyMask(row, bubble);
    }

    private void hookBubbleBinding() throws ReflectiveOperationException {
        // The fixed decorator list in BaseBubbleBuilderHook has no registration API. Use its NT binding surfaces.
        Class<?> holder = Initiator.loadClass("com.tencent.mobileqq.aio.msglist.holder.AIOBubbleMsgItemVB");
        Class<?> msgItem = Initiator.loadClass("com.tencent.mobileqq.aio.msg.AIOMsgItem");
        Method getRecord = msgItem.getMethod("getMsgRecord");
        Method getView = findHostViewGetter(holder);
        boolean usesUiState = HostInfo.requireMinQQVersion(QQVersion.QQ_9_2_30);
        Method bind = usesUiState ? findUniqueMethod(holder, method -> method.getName().equals("handleUIState")
                && method.getParameterCount() > 0) : findUniqueMethod(holder, method -> {
                    Class<?>[] args = method.getParameterTypes();
                    return method.getReturnType() == void.class && args.length == 4 && args[0] == int.class
                            && args[1] == msgItem.getSuperclass() && args[2] == List.class && args[3] == Bundle.class;
                });
        // Run on every bind, even after anti-recall is disabled, so recycled rows lose our overlay.
        HookUtils.hookAfterAlways(mOwner, bind, 49, param -> {
            if (param.hasThrowable()) return;
            View view = (View) getView.invoke(param.thisObject);
            if (view == null) return;
            clearRow(view);
            if (!isEnabled()) {
                return;
            }
            Object item = usesUiState ? param.args[0] : param.args[1];
            if (usesUiState && item != null) {
                item = XposedHelpers.callMethod(item, "b"); // UI state's message item accessor, as in the decorator dispatcher.
            }
            if (!msgItem.isInstance(item)) return;
            Object rawRecord = getRecord.invoke(item);
            if (!(rawRecord instanceof MsgRecord)) {
                return;
            }
            MsgRecord record = (MsgRecord) rawRecord;
            if (record.getMsgType() == MsgConstants.MSG_TYPE_GRAY_TIPS) {
                return;
            }
            bindRow(view, createKey(currentAccount(), record.getChatType(), record.getPeerUid(), record.getMsgSeq()));
        });
    }

    private boolean isEnabled() {
        return mOwner.isEnabled() && !LicenseStatus.sDisableCommonHooks;
    }

    private void refreshVisibleBubble(MessageKey key) {
        try {
            if (!key.account.equals(currentAccount())) {
                return;
            }
            for (Map.Entry<View, BoundBubble> entry : mBoundBubbles.entrySet()) {
                View view = entry.getKey();
                BoundBubble bubble = entry.getValue();
                if (view != null && key.equals(bubble.key)) {
                    applyMask(view, bubble);
                }
            }
        } catch (Exception | LinkageError e) {
            mOwner.traceError(e);
        }
    }

    private void applyMask(View view, BoundBubble bubble) {
        bubble.removeMask(view);
        synchronized (RECALLED) {
            if (!RECALLED.contains(bubble.key)) {
                return;
            }
        }
        if (!isEnabled()) {
            return;
        }
        int opacity = Math.max(0, Math.min(100, mOpacityPercent.getAsInt()));
        if (opacity > 0) {
            int alpha = Math.round(opacity * 255f / 100);
            float density = view.getResources().getDisplayMetrics().density;
            GradientDrawable mask = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{
                    Color.argb(alpha, 245, 248, 255), Color.argb(Math.round(alpha * 0.78f), 212, 220, 237)
            });
            mask.setCornerRadius(9 * density);
            mask.setStroke(Math.max(1, Math.round(density)), Color.argb(alpha, 177, 186, 210));
            bubble.mask = mask;
            mask.setBounds(0, 0, view.getWidth(), view.getHeight());
            view.getOverlay().add(mask);
            bubble.layout = (v, left, top, right, bottom, ol, ot, or, ob) ->
                    mask.setBounds(0, 0, right - left, bottom - top);
            view.addOnLayoutChangeListener(bubble.layout);
        }
    }

    private static Method findHostViewGetter(Class<?> holder) throws NoSuchMethodException {
        try {
            Method method = holder.getMethod("getHostView");
            if (View.class.isAssignableFrom(method.getReturnType())) {
                return method;
            }
        } catch (NoSuchMethodException ignored) {
            // Older versions obfuscate the accessor name.
        }
        return findUniqueMethod(holder, method -> Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers())
                && method.getReturnType() == View.class && method.getParameterCount() == 0 && !method.isBridge());
    }

    private static Method findUniqueMethod(Class<?> type, Predicate<Method> predicate) throws NoSuchMethodException {
        Method found = null;
        for (Method method : type.getDeclaredMethods()) {
            if (predicate.test(method)) {
                if (found != null) {
                    throw new NoSuchMethodException("Ambiguous bubble binding method in " + type.getName());
                }
                found = method;
            }
        }
        if (found == null) {
            throw new NoSuchMethodException("No matching bubble binding method in " + type.getName());
        }
        found.setAccessible(true);
        return found;
    }

    @Nullable
    private static String currentAccount() {
        AppRuntime runtime = AppRuntimeHelper.getAppRuntime();
        return runtime == null ? null : runtime.getAccount();
    }

    @Nullable
    private static MessageKey createKey(@Nullable String account, int chatType, @Nullable String peer, long seq) {
        if (account == null || account.isEmpty() || account.equals("0") || peer == null || peer.isEmpty() || seq <= 0
                || (chatType != ChatTypeConstants.C2C && chatType != ChatTypeConstants.GROUP
                && chatType != LEGACY_CHAT_OFFSET && chatType != LEGACY_CHAT_OFFSET + 1)) {
            return null;
        }
        return new MessageKey(account, chatType, peer, seq);
    }

    private static final class BoundBubble {
        final MessageKey key;
        GradientDrawable mask;
        View.OnLayoutChangeListener layout;

        BoundBubble(MessageKey key) {
            this.key = key;
        }

        void removeMask(View view) {
            if (mask != null) {
                view.removeOnLayoutChangeListener(layout);
                view.getOverlay().remove(mask);
                layout = null;
                mask = null;
            }
        }
    }

    private static final class MessageKey {
        final String account;
        final int chatType;
        final String peer;
        final long seq;

        MessageKey(String account, int chatType, String peer, long seq) {
            this.account = account;
            this.chatType = chatType;
            this.peer = peer;
            this.seq = seq;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof MessageKey)) {
                return false;
            }
            MessageKey that = (MessageKey) other;
            return chatType == that.chatType && seq == that.seq && peer.equals(that.peer) && account.equals(that.account);
        }

        @Override
        public int hashCode() {
            return Objects.hash(account, chatType, peer, seq);
        }
    }
}
