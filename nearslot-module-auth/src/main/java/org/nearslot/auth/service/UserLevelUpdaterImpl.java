package org.nearslot.auth.service;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.RequiredArgsConstructor;
import org.nearslot.auth.entity.User;
import org.nearslot.auth.mapper.UserMapper;
import org.nearslot.common.api.UserLevelUpdater;
import org.springframework.stereotype.Service;

/**
 * 会员等级升级实现（FR-1.4 / ADR-029）。
 *
 * Lv1..Lv10 按累计消费（分）单调升级，阈值外置 {@code nearslot.auth.level-thresholds-cent}
 * （逗号分隔 9 个阈值，分别对应 Lv2..Lv10），不写死业务策略值（ADR-030）。
 * 用 {@code UPDATE ... WHERE level < target} 条件更新，保证并发下等级单调不回退。
 */
@Service
@RequiredArgsConstructor
public class UserLevelUpdaterImpl implements UserLevelUpdater {

    private final UserMapper userMapper;
    private final org.nearslot.auth.config.AuthProperties props;

    @Override
    public int upgradeBySpent(Long userId, long totalSpentCent) {
        if (userId == null || totalSpentCent <= 0) return 0;
        int target = 1;
        for (long threshold : props.getLevelThresholdsCent()) {
            if (totalSpentCent >= threshold) target++;
            else break;
        }
        target = Math.min(target, 10);
        if (target <= 1) {
            User current = userMapper.selectById(userId);
            return current == null || current.getLevel() == null ? 0 : current.getLevel();
        }
        userMapper.update(null, new UpdateWrapper<User>()
            .eq("id", userId)
            .lt("level", target)
            .set("level", target));
        User u = userMapper.selectById(userId);
        return u == null || u.getLevel() == null ? 0 : u.getLevel();
    }
}
