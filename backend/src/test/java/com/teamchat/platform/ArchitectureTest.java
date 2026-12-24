package com.teamchat.platform;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * Module rules from docs/architecture/ARCHITECTURE.md §3. They fail the build when code introduces
 * a dependency cycle between modules, reaches into another module's internals, or makes shared
 * infrastructure depend on a module. Rules for modules that don't exist yet pass trivially and start
 * guarding as soon as the module is added.
 */
@AnalyzeClasses(packages = "com.teamchat.platform", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String ROOT = "com.teamchat.platform";

    @ArchTest
    static final ArchRule modulesHaveNoDependencyCycles = slices()
            .matching(ROOT + ".(*)..")
            .should().beFreeOfCycles();

    @ArchTest
    static final ArchRule commonDoesNotDependOnBusinessModules = noClasses()
            .that().resideInAPackage(ROOT + ".common..")
            .should().dependOnClassesThat().resideOutsideOfPackages(
                    ROOT + ".common..", "java..", "javax..", "jakarta..",
                    "org.springframework..", "org.slf4j..", "tools.jackson..", "com.fasterxml.jackson..",
                    "io.micrometer..", "io.lettuce..");

    @ArchTest
    static final ArchRule otherModulesOnlyUseTheIdentityApi = onlyApiOf("identity");

    @ArchTest
    static final ArchRule otherModulesOnlyUseTheWorkspaceApi = onlyApiOf("workspace");

    @ArchTest
    static final ArchRule otherModulesOnlyUseTheConversationApi = onlyApiOf("conversation");

    @ArchTest
    static final ArchRule otherModulesOnlyUseTheMessagingApi = onlyApiOf("messaging");

    @ArchTest
    static final ArchRule otherModulesOnlyUseTheAttachmentApi = onlyApiOf("attachment");

    @ArchTest
    static final ArchRule otherModulesOnlyUseTheRealtimeApi = onlyApiOf("realtime");

    /**
     * ARCHITECTURE §3: realtime moves frames between Redis and sockets and knows no business module.
     * Business modules publish through realtime.api, never the other way round.
     */
    @ArchTest
    static final ArchRule realtimeDependsOnNoBusinessModule = noClasses()
            .that().resideInAPackage(ROOT + ".realtime..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    ROOT + ".workspace..", ROOT + ".conversation..", ROOT + ".messaging..",
                    ROOT + ".attachment..", ROOT + ".demo..")
            .allowEmptyShould(true);

    /** The demo module drives the others; nothing may depend on it. */
    @ArchTest
    static final ArchRule nothingDependsOnDemo = noClasses()
            .that().resideOutsideOfPackage(ROOT + ".demo..")
            .should().dependOnClassesThat().resideInAPackage(ROOT + ".demo..")
            .allowEmptyShould(true);

    /**
     * The production image runs on a JRE without the jdk.random module, so these calls fail at
     * start-up there while working in tests (project 1, handbook Bug 5). Use ThreadLocalRandom.
     */
    @ArchTest
    static final ArchRule noRandomGeneratorFactoriesMissingFromTheProductionJre = noClasses()
            .should().callMethod(java.util.random.RandomGenerator.class, "getDefault")
            .orShould().callMethod(java.util.random.RandomGenerator.class, "of", String.class)
            .orShould().callMethod(java.util.random.RandomGeneratorFactory.class, "of", String.class)
            .as("No RandomGenerator.getDefault()/of(): jdk.random is not in the production JRE");

    /** Code outside a module may use its {@code api} package, never its internals. */
    private static ArchRule onlyApiOf(String module) {
        String root = ROOT + "." + module;
        return noClasses()
                .that().resideOutsideOfPackage(root + "..")
                .should().dependOnClassesThat().resideInAPackage(root)
                .as("Other modules only use " + module + ".api")
                .allowEmptyShould(true);
    }
}
