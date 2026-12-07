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

import android.os.Bundle;
import android.view.View;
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

/** Applies anti-recall opacity to NT chat bubbles without changing the message record. */
public final class RecallBubbleBinding {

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
        if (sInstance != null || !SyncUtils.isMainProcess() || !QAppUtils.isQQnt()) {
            return;
        }
        RecallBubbleBinding adapter = new RecallBubbleBinding(owner, opacityPercent);
        adapter.hookBubbleBinding();
        sInstance = adapter;
    }

    /**
     * Marks a blocked NT recall in the main process. Use the conversation UID for C2C or the decimal group code for groups.
     * Returns true only if a valid new marker was inserted. Markers do not survive process restart.
     */
    public static boolean markRecalled(int chatType, @Nullable String peerUid, long msgSeq) {
        if (!SyncUtils.isMainProcess()) {
            return false;
        }
        MessageKey key = createKey(currentAccount(), chatType, peerUid, msgSeq);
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
        // Run on every bind, even after anti-recall is disabled, so recycled views lose our previous alpha.
        HookUtils.hookAfterAlways(mOwner, bind, 49, param -> {
            View view = (View) getView.invoke(param.thisObject);
            if (view == null) {
                return;
            }
            BoundBubble previous = mBoundBubbles.remove(view);
            if (previous != null) {
                previous.restoreAlpha(view);
            }
            if (param.hasThrowable() || !isEnabled()) {
                return;
            }
            Object item = usesUiState ? param.args[0] : param.args[1];
            if (usesUiState && item != null) {
                item = XposedHelpers.callMethod(item, "b"); // UI state's message item accessor, as in the decorator dispatcher.
            }
            Object rawRecord = item == null ? null : getRecord.invoke(item);
            if (!(rawRecord instanceof MsgRecord)) {
                return;
            }
            MsgRecord record = (MsgRecord) rawRecord;
            if (record.getMsgType() == MsgConstants.MSG_TYPE_GRAY_TIPS) {
                return;
            }
            MessageKey key = createKey(currentAccount(), record.getChatType(), record.getPeerUid(), record.getMsgSeq());
            if (key != null) {
                BoundBubble bubble = new BoundBubble(key);
                mBoundBubbles.put(view, bubble);
                applyOpacity(view, bubble);
            }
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
                    applyOpacity(view, bubble);
                }
            }
        } catch (Exception | LinkageError e) {
            mOwner.traceError(e);
        }
    }

    private void applyOpacity(View view, BoundBubble bubble) {
        bubble.restoreAlpha(view);
        synchronized (RECALLED) {
            if (!RECALLED.contains(bubble.key)) {
                return;
            }
        }
        if (!isEnabled()) {
            return;
        }
        int opacity = Math.max(0, Math.min(100, mOpacityPercent.getAsInt()));
        if (opacity < 100) {
            bubble.originalAlpha = view.getAlpha();
            bubble.appliedAlpha = bubble.originalAlpha * (opacity / 100f);
            view.setAlpha(bubble.appliedAlpha);
            bubble.dimmed = true;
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
        return findUniqueMethod(holder, method -> method.getModifiers() == Modifier.PUBLIC
                && method.getReturnType() == View.class && method.getParameterCount() == 0);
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
                || (chatType != ChatTypeConstants.C2C && chatType != ChatTypeConstants.GROUP)) {
            return null;
        }
        return new MessageKey(account, chatType, peer, seq);
    }

    private static final class BoundBubble {
        final MessageKey key;
        boolean dimmed;
        float originalAlpha;
        float appliedAlpha;

        BoundBubble(MessageKey key) {
            this.key = key;
        }

        void restoreAlpha(View view) {
            // If the host changed alpha at bind time, keep what it set rather than overwriting it.
            if (dimmed && view.getAlpha() == appliedAlpha) {
                view.setAlpha(originalAlpha);
            }
            dimmed = false;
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
