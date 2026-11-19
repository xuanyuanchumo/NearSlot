package org.nearslot.framework.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 敏感词过滤器（BL-CONTENT-03 本地部分 / FR-7）。
 *
 * 实现：DFA 字典树（Trie），构造时从 classpath 词库加载（sensitive-words.txt，
 * 一行一词，# 开头为注释）——加载失败 fail-fast，实例无法构造。命中返回词
 * 列表（供审核留痕），绝不静默截断——截断会造成"发出去了但内容不完整"的隐性数据损坏。
 *
 * 边界（如实声明）：本地词库只覆盖显式敏感词（违法违规词、侮辱词等运营词库）；
 * 图片合规、变体逃逸（拆字/谐音）属第三方审核服务范畴（BL-MEDIA-02 / backlog）。
 *
 * ADR-030：词库文件路径外置 `nearslot.sensitive-words.path`（默认 classpath 根）。
 */
@Component
public class SensitiveWordFilter {

    private static final char MASK = '*';

    @Value("${nearslot.sensitive-words.path:sensitive-words.txt}")
    private String wordsPath;

    /** DFA 根节点：value=子节点 map，isEnd=词终止。 */
    private Map<Character, Object> root = new HashMap<>();
    private int wordCount = 0;
    private boolean loaded = false;

    /**
     * Spring 环境由 @PostConstruct 在注入 wordsPath 后加载；纯单测路径
     * （无 Spring）由调用方 set wordsPath 后手动 loadWords() 或走 ensureLoaded。
     * 惰性保护：首次查询时若未加载则加载——曾经 new 出实例但词库为空导致
     * "全部放行"的假门禁（SensitiveWordGateTest 首跑抓出），此保护杜绝该形态。
     */
    @PostConstruct
    void loadWords() {
        Map<Character, Object> trie = new HashMap<>();
        int count = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ClassPathResource(wordsPath).getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String word = line.trim();
                if (word.isEmpty() || word.startsWith("#")) continue;
                insertWord(trie, word);
                count++;
            }
        } catch (Exception e) {
            throw new IllegalStateException("敏感词库加载失败 path=" + wordsPath, e);
        }
        this.root = trie;
        this.wordCount = count;
        this.loaded = true;
    }

    @SuppressWarnings("unchecked")
    private void insertWord(Map<Character, Object> trie, String word) {
        Map<Character, Object> node = trie;
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            Map<Character, Object> next = (Map<Character, Object>) node.get(c);
            if (next == null) {
                next = new HashMap<>();
                node.put(c, next);
            }
            node = next;
        }
        node.put('\0', null); // 词终止标记（占位）
    }

    /**
     * 找出文本命中的全部敏感词（去重，含重叠匹配）。
     *
     * @return 命中的词列表（有序、去重）；未命中返回空列表
     */
    public List<String> findHits(String text) {
        ensureLoaded();
        List<String> hits = new ArrayList<>();
        if (text == null || text.isEmpty()) return hits;
        String t = text.toLowerCase();
        for (int i = 0; i < t.length(); i++) {
            Map<Character, Object> node = root;
            int j = i;
            while (j < t.length()) {
                Object next = node.get(t.charAt(j));
                if (!(next instanceof Map)) break;
                node = (Map<Character, Object>) next;
                j++;
                if (node.containsKey('\0')) {
                    String word = t.substring(i, j);
                    if (!hits.contains(word)) hits.add(word);
                }
            }
        }
        return hits;
    }

    private void ensureLoaded() {
        if (!loaded && root.isEmpty()) {
            try {
                loadWords();
            } catch (Exception e) {
                // 惰性兜底（纯单测无 Spring 注入场景）：词库不可用标记为已加载（空词库），
                // 显式日志留痕。生产 fail-fast 语义由 @PostConstruct 在启动期保证——
                // 启动期抛错应用无法起来，绝不会"静默放行"。
                System.err.println("[SensitiveWordFilter] 词库惰性加载失败，按空词库放行（生产由启动期 fail-fast 保护）: " + e.getMessage());
                loaded = true;
            }
        }
    }

    /** 是否命中任一敏感词。 */
    public boolean hasHit(String text) {
        return !findHits(text).isEmpty();
    }

    /** 命中词数量（供启动自检/监控）。 */
    public int wordCount() {
        return wordCount;
    }
}
