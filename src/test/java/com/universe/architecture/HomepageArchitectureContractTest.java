package com.universe.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "com.universe", importOptions = {ImportOption.DoNotIncludeTests.class})
public class HomepageArchitectureContractTest {

    @ArchTest
    public static final ArchRule homepageDomainMustRemainFrameworkFree =
            noClasses()
                    .that().resideInAPackage("com.universe.homepage.domain..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.homepage.application..",
                            "com.universe.homepage.infrastructure..",
                            "com.universe.homepage.entry..",
                            "com.universe.media..",
                            "com.universe.identity..",
                            "com.universe.novel..",
                            "com.universe.screen..",
                            "com.universe.wiki..",
                            "com.universe.community..",
                            "jakarta.persistence..",
                            "org.hibernate..",
                            "jakarta.servlet..",
                            "org.thymeleaf..",
                            "org.springframework..",
                            "com.fasterxml.jackson.."
                    )
                    .because("Homepage domain must remain pure Java, framework-free, and isolated from outer layers")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule homepageApplicationMustNotDependOnInfrastructureOrJpa =
            noClasses()
                    .that().resideInAPackage("com.universe.homepage.application..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.homepage.infrastructure..",
                            "com.universe.homepage.entry..",
                            "com.universe.media.domain..",
                            "com.universe.media.application..",
                            "com.universe.media.infrastructure..",
                            "jakarta.persistence..",
                            "org.hibernate..",
                            "org.springframework.data.jpa.."
                    )
                    .because("Homepage application layer must depend only on domain, ports, and public contracts")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule homepageMediaInfrastructureMustOnlyUseMediaPublicContracts =
            noClasses()
                    .that().resideInAPackage("com.universe.homepage.infrastructure.media..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.media.domain..",
                            "com.universe.media.application..",
                            "com.universe.media.infrastructure.."
                    )
                    .because("Homepage media adapters must interact exclusively through Media public contracts")
                    .allowEmptyShould(true);
}
