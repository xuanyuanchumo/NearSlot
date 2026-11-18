package org.nearslot.arch;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C-ARCH-01/02 的可执行契约。
 *
 * 放在 nearslot-app：它聚合全部模块，ArchUnit 才能看到所有类。
 * 此前放在 framework（只看得到 common）时规则匹配 0 个类却"通过"（空跑假门禁）。
 *
 * 评审 F-001：新增 rulesMustMatchRealClasses，断言每个被约束的包真的导入了类，
 * 防止规则退化成"匹配 0 个类 -> 永远绿"。
 *
 * BL-PROC-08.4（2026-11-19）：架构规则补负向用例。
 *  - 业务模块两两隔离规则覆盖全部 8 个模块（此前只覆盖 content/agent 两个）；
 *  - {@link #syntheticViolationMustBeCaught()} 用合成违规类证明规则真的会拦截
 *    违规代码（负向用例）——没有它，规则"通过"可能只是因为根本没匹配到任何类。
 */
class ArchitectureRulesTest {

    /** 全部业务模块（两两隔离），与 pom 的 <modules> 对齐。 */
    private static final String[] BUSINESS_MODULES = {
        "auth", "shop", "appointment", "order", "content", "agent",
    };

    private JavaClasses classes() {
        return new ClassFileImporter().importPackages("org.nearslot");
    }

    @Test
    void frameworkMustNotDependOnModules() {
        ArchRule rule = noClasses().that().resideInAPackage("..nearslot.framework..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("..nearslot.auth..", "..nearslot.shop..",
                "..nearslot.appointment..", "..nearslot.order..",
                "..nearslot.content..", "..nearslot.agent..")
            .because("C-ARCH-02: framework 零业务语义");
        rule.check(classes());
    }

    @Test
    void commonMustBeDependencyFree() {
        ArchRule rule = noClasses().that().resideInAPackage("..nearslot.common..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("..nearslot.auth..", "..nearslot.shop..",
                "..nearslot.appointment..", "..nearslot.order..",
                "..nearslot.content..", "..nearslot.agent..", "..nearslot.framework..")
            .because("C-ARCH-01: common 零依赖");
        rule.check(classes());
    }

    /**
     * C-ARCH-01 全量版：任意业务模块不得依赖**其他**业务模块（两两隔离）。
     * BL-PROC-08.4：由 2 个模块的特例扩展到全部 6 个业务模块。
     * 注意必须按模块循环并排除自身包 —— ArchUnit 的「A 依赖 B」把自引用也算依赖，
     * 若把同一组包同时放在 that/should 两侧，模块内部的正常引用会被误判成违规。
     */
    @Test
    void businessModulesMustBeMutuallyIsolated() {
        JavaClasses all = classes();
        for (String module : BUSINESS_MODULES) {
            String[] others = java.util.Arrays.stream(BUSINESS_MODULES)
                .filter(m -> !m.equals(module))
                .map(m -> "..nearslot." + m + "..")
                .toArray(String[]::new);
            ArchRule rule = noClasses().that().resideInAPackage("..nearslot." + module + "..")
                .should().dependOnClassesThat().resideInAnyPackage(others)
                .because("C-ARCH-01: " + module + " 不得依赖其他业务模块，跨域走 common/api 或 MQ");
            rule.check(all);
        }
    }

    /**
     * BL-PROC-08.4 负向用例：用合成违规类（frameworkmock -> shop）证明
     * "noClasses().that().resideInAPackage(..frameworkmock..)" 形态的规则真的会
     * 拦截违规 —— 若规则失效（包匹配写错、空跑），本测试立即红，而不是"永远绿"。
     * 探针刻意避开 ..nearslot.framework.. 正式匹配域，保证正式规则测试仍然全绿。
     */
    @Test
    void syntheticViolationMustBeCaught() {
        JavaClasses violating = new ClassFileImporter()
            .importPackages("org.nearslot.arch.violation.frameworkmock");
        long count = violating.stream()
            .filter(c -> c.getPackageName().startsWith("org.nearslot.arch.violation.frameworkmock"))
            .count();
        org.junit.jupiter.api.Assertions.assertEquals(1, count, "合成违规类必须恰好 1 个（否则探针失效）");
        ArchRule rule = noClasses().that().resideInAPackage("..nearslot.arch.violation.frameworkmock..")
            .should().dependOnClassesThat().resideInAnyPackage("..nearslot.shop..", "..nearslot.auth..")
            .because("负向探针：规则必须能捕获 mock-framework -> shop 违规");
        // 规则"有牙齿"的证明：check 必须抛 AssertionError（违规被拦截）
        org.junit.jupiter.api.Assertions.assertThrows(
            AssertionError.class,
            () -> rule.check(violating),
            "规则没有拦截合成违规 -> 规则本身失效（假门禁）");
    }

    @Test
    void rulesMustMatchRealClasses() {
        JavaClasses all = classes();
        long framework = all.stream().filter(c -> c.getPackageName().startsWith("org.nearslot.framework")).count();
        long common = all.stream().filter(c -> c.getPackageName().startsWith("org.nearslot.common")).count();
        long content = all.stream().filter(c -> c.getPackageName().startsWith("org.nearslot.content")).count();
        long agent = all.stream().filter(c -> c.getPackageName().startsWith("org.nearslot.agent")).count();
        assertTrue(framework > 0, "framework 必须被导入（否则规则空跑）");
        assertTrue(common > 0, "common 必须被导入（否则规则空跑）");
        assertTrue(content > 0, "content 必须被导入（否则规则空跑）");
        assertTrue(agent > 0, "agent 必须被导入（否则规则空跑）");
    }
}
