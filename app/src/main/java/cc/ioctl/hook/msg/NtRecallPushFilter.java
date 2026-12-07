package cc.ioctl.hook.msg;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.github.qauxv.proto.trpc.msg.C2CMsgRecallOuterClass.C2CMsgRecall;
import io.github.qauxv.proto.trpc.msg.GroupMsgRecallOuterClass.GroupMsgRecall;
import io.github.qauxv.proto.trpc.msg.InfoSyncPushOuterClass.InfoSyncPush;
import io.github.qauxv.proto.trpc.msg.MessageOuterClass.Message;
import io.github.qauxv.proto.trpc.msg.MsgPushOuterClass.MsgPush;
import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import java.util.function.Supplier;

/** Selectively handles incoming recalls before the native session consumes them. */
final class NtRecallPushFilter {
    static final String ONLINE = "trpc.msg.olpush.OlPushService.MsgPush";
    static final String SYNC = "trpc.msg.register_proxy.RegisterProxy.InfoSyncPush";

    static final class Event {
        final int chatType, clientSeq;
        final String peer, operator, author, to;
        final long random, time, uid, seq;

        Event(int chatType, String peer, String operator, String author, String to,
                long random, long time, long uid, long seq, int clientSeq) {
            this.chatType = chatType;
            this.peer = peer;
            this.operator = operator;
            this.author = author;
            this.to = to;
            this.random = random;
            this.time = time;
            this.uid = uid;
            this.seq = seq;
            this.clientSeq = clientSeq;
        }
    }

    static final class Result {
        final byte[] filteredPayload;
        final List<Event> events;

        Result(byte[] filteredPayload, List<Event> events) {
            this.filteredPayload = filteredPayload;
            this.events = events;
        }
    }

    private NtRecallPushFilter() {}

    static Result filter(String command, byte[] payload, Supplier<String> selfUid) {
        if ((!ONLINE.equals(command) && !SYNC.equals(command)) || payload.length == 0) return null;
        try {
            if (ONLINE.equals(command)) {
                MsgPush push = MsgPush.parseFrom(payload);
                List<Event> events = events(push.getMessage(), selfUid, null);
                return events.isEmpty() ? null : new Result(null, events);
            }
            InfoSyncPush push = InfoSyncPush.parseFrom(payload);
            if (!push.hasSyncMsgRecall()) return null;
            var sync = push.getSyncMsgRecall();
            var filtered = sync.toBuilder();
            List<Event> all = new ArrayList<>();
            for (int i = 0; i < sync.getBodyCount(); i++) {
                var body = sync.getBody(i);
                var newBody = body.toBuilder().clearMsg();
                boolean changed = false;
                for (Message message : body.getMsgList()) {
                    List<Event> matched;
                    try {
                        matched = events(message, selfUid, body.getPeerUid());
                    } catch (InvalidProtocolBufferException e) {
                        matched = Collections.emptyList();
                    }
                    if (matched.isEmpty()) newBody.addMsg(message);
                    else {
                        changed = true;
                        all.addAll(matched);
                    }
                }
                if (changed) filtered.setBody(i, newBody.build());
            }
            return all.isEmpty() ? null : new Result(push.toBuilder().setSyncMsgRecall(filtered.build()).build().toByteArray(), all);
        } catch (InvalidProtocolBufferException | RuntimeException | LinkageError e) {
            // Never alter an unrecognized payload or impede delivery if account lookup fails.
            return null;
        }
    }

    private static List<Event> events(Message msg, Supplier<String> selfUid, String syncPeer)
            throws InvalidProtocolBufferException {
        if (!msg.hasContentHead() || !msg.hasBody() || !msg.getBody().hasMsgContent()) return Collections.emptyList();
        int type = msg.getContentHead().getType();
        int subType = msg.getContentHead().getSubType();
        boolean c2c = type == 528 && subType == 138;
        boolean group = type == 732 && subType == 17;
        if (!c2c && !group) return Collections.emptyList();
        ByteString content = msg.getBody().getMsgContent();
        String self = selfUid.get();
        if (self == null || self.isEmpty()) return Collections.emptyList();
        List<Event> result = new ArrayList<>();
        if (c2c) {
            for (var item : C2CMsgRecall.parseFrom(content).getMsgInfosList()) {
                String peer = item.getFromUid();
                if (peer.isEmpty() || self.equals(peer) || !self.equals(item.getToUid()) || item.getMsgSeq() == 0
                        || (syncPeer != null && !syncPeer.isEmpty() && !syncPeer.equals(peer))) return Collections.emptyList();
                result.add(new Event(1, peer, peer, peer, self, item.getRandomId(), item.getTimestamp(),
                        item.getMsgUid(), item.getMsgSeq(), item.getMsgClientSeq()));
            }
        } else {
            if (content.size() < 8) return Collections.emptyList();
            var recall = GroupMsgRecall.parseFrom(content.substring(7));
            if (recall.getOpType() != 7 || recall.getGroupCode() == 0 || !recall.hasMsgRecall()) return Collections.emptyList();
            String peer = Integer.toUnsignedString(recall.getGroupCode());
            if (syncPeer != null && !syncPeer.isEmpty() && !syncPeer.equals(peer)) return Collections.emptyList();
            String operator = recall.getMsgRecall().getOperatorUid();
            if (operator.isEmpty() || self.equals(operator)) return Collections.emptyList();
            for (var item : recall.getMsgRecall().getMsgInfosList()) {
                if (item.getMsgAuthorUid().isEmpty() || item.getMsgSeq() == 0) return Collections.emptyList();
                result.add(new Event(2, peer, operator, item.getMsgAuthorUid(), peer,
                        Integer.toUnsignedLong(item.getRandomId()), item.getTimestamp(), 0,
                        Integer.toUnsignedLong(item.getMsgSeq()), 0));
            }
        }
        return result;
    }
}
