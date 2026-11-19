package org.nearslot.framework.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 敏感词过滤器测试（BL-CONTENT-03）。
 *
 * 锁死语义：DFA 命中 / 去重 / 空文本放行 / 词库加载失败 fail-fast 启动
 * （绝不允许"词库没加载就静默放行"）。
 * 用纯反射注入 wordsPath（framework 无 spring-test 依赖）。
 */
class SensitiveWordFilterTest {

    private SensitiveWordFilter newFilter() throws Exception {
        SensitiveWordFilter f = new SensitiveWordFilter();
        Field path = SensitiveWordFilter.class.getDeclaredField("wordsPath");
        path.setAccessible(true);
        path.set(f, "sensitive-words.txt");
        Method init = SensitiveWordFilter.class.getDeclaredMethod("loadWords");
        init.setAccessible(true);
        init.invoke(f);
        return f;
    }

    @Test
    @DisplayName("命中：精确词 + 包含在长文本中")
    void findsHits() throws Exception {
        SensitiveWordFilter f = newFilter();
        List<String> hits = f.findHits("这是一段包含赌博内容的文本");
        assertEquals(List.of("赌博"), hits);
        assertTrue(f.hasHit("违禁词示例一和违禁词示例二都命中"));
    }

    @Test
    @DisplayName("未命中与空文本放行")
    void cleanTextPasses() throws Exception {
        SensitiveWordFilter f = newFilter();
        assertTrue(f.findHits("正常的服务体验分享").isEmpty());
        assertTrue(f.findHits(null).isEmpty());
        assertTrue(f.findHits("").isEmpty());
        assertFalse(f.hasHit("正常文本"));
    }

    @Test
    @DisplayName("重复命中去重")
    void dedup() throws Exception {
        SensitiveWordFilter f = newFilter();
        List<String> hits = f.findHits("赌博赌博赌博");
        assertEquals(List.of("赌博"), hits, "重复命中去重");
    }

    @Test
    @DisplayName("词库加载失败 -> fail-fast（不允许静默放行）")
    void missingWordlistFailsFast() throws Exception {
        SensitiveWordFilter f = new SensitiveWordFilter();
        Field path = SensitiveWordFilter.class.getDeclaredField("wordsPath");
        path.setAccessible(true);
        path.set(f, "definitely-missing-words.txt");
        Method init = SensitiveWordFilter.class.getDeclaredMethod("loadWords");
        init.setAccessible(true);
        assertThrows(Exception.class, () -> init.invoke(f),
            "词库缺失必须 fail-fast，不允许静默放行");
    }
}
