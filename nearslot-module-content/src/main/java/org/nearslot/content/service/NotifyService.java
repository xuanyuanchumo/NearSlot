package org.nearslot.content.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.nearslot.content.entity.UserNotification;
import org.nearslot.content.mapper.UserNotificationMapper;
import org.nearslot.framework.id.IdGenerator;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 站内通知服务（BL-OPS-02 / FR-13）。
 *
 * 单一写入口 {@link #notify}：所有事件源（商家回复评价 BL-REVIEW-04、点赞、评论、
 * 关注、系统公告）都汇到这里，失败只记日志不抛——通知是展示性旁路，
 * 不允许它拖垮主业务事务。
 *
 * 未读数是展示性旁路数据：每次读取按 user_id + is_read 走索引做 DB COUNT（只返回标量），
 * 不把整行拉回 JVM，也不维护容易与真实未读行漂移的冗余计数。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotifyService {

    private final UserNotificationMapper notificationMapper;

    /**
     * 写一条通知（旁路语义：失败记日志，绝不抛出）。
     *
     * @param userId  接收人
     * @param type    reply/like/comment/follow/system
     * @param title   标题
     * @param content 正文
     * @param refId   关联业务 ID（可空）
     */
    public void notify(Long userId, String type, String title, String content, Long refId) {
        if (userId == null) return;
        try {
            UserNotification n = new UserNotification();
            n.setId(IdGenerator.nextId());
            n.setUserId(userId);
            n.setType(type == null ? "system" : type);
            n.setTitle(title == null ? "" : title);
            n.setContent(content == null ? "" : content);
            n.setRefId(refId);
            n.setIsRead(0);
            notificationMapper.insert(n);
        } catch (Exception e) {
            log.warn("通知写入失败（旁路不抛）userId={} type={} refId={}", userId, type, refId, e);
        }
    }

    /** 通知列表（本人，按 id 倒序）。page/size 统一夹取，杜绝负数与超大 size 直拼 SQL。 */
    public List<Map<String, Object>> listMine(Long userId, long page, long size) {
        long safePage = page < 1 ? 1 : page;
        long safeSize = size < 1 ? 20 : Math.min(size, 100);
        long offset = (safePage - 1) * safeSize;
        List<UserNotification> rows = notificationMapper.selectList(
            new QueryWrapper<UserNotification>()
                .eq("user_id", userId)
                .orderByDesc("id")
                .last("LIMIT " + safeSize + " OFFSET " + offset));
        return rows.stream().map(n -> {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", String.valueOf(n.getId()));
            m.put("type", n.getType());
            m.put("title", n.getTitle());
            m.put("content", n.getContent());
            m.put("refId", n.getRefId() == null ? "" : String.valueOf(n.getRefId()));
            m.put("isRead", n.getIsRead() != null && n.getIsRead() == 1);
            return m;
        }).toList();
    }

    /**
     * 未读数（走 user_id + is_read 索引，DB 侧 COUNT 只返回标量）。
     *
     * 审计修复：此前实现用 selectList 拉回全部未读行再 size()，未读上千条时
     * 每次轮询都要把整行数据传输回 JVM，内存与网络随未读数线性放大（违反下推规范）。
     */
    public long unreadCount(Long userId) {
        Long count = notificationMapper.selectCount(
            new QueryWrapper<UserNotification>()
                .eq("user_id", userId)
                .eq("is_read", 0));
        return count == null ? 0 : count;
    }

    /** 标记一条已读（本人）。 */
    public void markRead(Long userId, Long id) {
        notificationMapper.update(null,
            new UpdateWrapper<UserNotification>()
                .eq("id", id)
                .eq("user_id", userId)
                .set("is_read", 1));
    }

    /** 全部已读（本人）。 */
    public void markAllRead(Long userId) {
        notificationMapper.update(null,
            new UpdateWrapper<UserNotification>()
                .eq("user_id", userId)
                .eq("is_read", 0)
                .set("is_read", 1));
    }
}
