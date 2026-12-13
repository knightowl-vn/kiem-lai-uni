package com.universe.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.universe.wiki.application.article.query.character.WikiCharacterAdminQueryService;
import com.universe.wiki.application.article.query.character.WikiCharacterPublicQueryService;
import com.universe.wiki.application.ports.WikiAdminAuthorizationPort;
import com.universe.wiki.application.ports.WikiPublicCoverImageDeliveryPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterAdminDiagnosticDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterDiagnosticState;
import com.universe.wiki.contracts.interfaces.WikiCharacterAdminContract;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Focused architecture contract rules for K1A Wiki character capabilities.
 */
@AnalyzeClasses(packages = "com.universe", importOptions = {ImportOption.DoNotIncludeTests.class})
public class WikiCharacterArchitectureContractTest {

    @ArchTest
    public static final ArchRule wikiMustNeverDependOnScreen =
            noClasses()
                    .that().resideInAPackage("com.universe.wiki..")
                    .should().dependOnClassesThat().resideInAPackage("com.universe.screen..")
                    .because("Wiki bounded context must remain independent and never depend on Screen")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule wikiCharacterContractsMustNotExposeInternalsOrPersistence =
            noClasses()
                    .that().resideInAPackage("com.universe.wiki.contracts.dto.character..")
                    .or().haveFullyQualifiedName(WikiCharacterPublicContract.class.getName())
                    .or().haveFullyQualifiedName(WikiCharacterAdminContract.class.getName())
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.wiki.domain..",
                            "com.universe.wiki.application..",
                            "com.universe.wiki.infrastructure..",
                            "com.universe.wiki.entry..",
                            "com.universe.screen..",
                            "jakarta.persistence..",
                            "org.hibernate..",
                            "org.springframework.security..",
                            "jakarta.servlet.."
                    )
                    .because("Wiki character contract interfaces and DTOs must remain pure data contracts without leaking Wiki internals, persistence entities, security internals, or Screen types")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule wikiCharacterPublicBoundaryMustRemainSeparateFromAdminBoundary =
            noClasses()
                    .that().haveFullyQualifiedName(WikiCharacterPublicContract.class.getName())
                    .or().haveFullyQualifiedName(WikiCharacterPublicQueryService.class.getName())
                    .should().dependOnClassesThat().haveFullyQualifiedName(WikiCharacterAdminContract.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(WikiCharacterAdminQueryService.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(WikiCharacterAdminDiagnosticDTO.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(WikiCharacterDiagnosticState.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(WikiAdminAuthorizationPort.class.getName())
                    .because("Published-only Wiki public character capabilities must remain strictly separated from authorized Admin diagnostics and validation capabilities")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule wikiCharacterAdminQueryServiceMustNotTriggerMediaDelivery =
            noClasses()
                    .that().haveFullyQualifiedName(WikiCharacterAdminQueryService.class.getName())
                    .should().dependOnClassesThat().resideInAnyPackage("com.universe.media..")
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(WikiPublicCoverImageDeliveryPort.class.getName())
                    .because("Admin character eligibility validation and diagnostics must not perform Media image delivery work")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule wikiCharacterApplicationServicesMustStayDecoupledFromSecurityAndPersistenceInternals =
            noClasses()
                    .that().resideInAPackage("com.universe.wiki.application.article.query.character..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.wiki.infrastructure..",
                            "com.universe.wiki.entry..",
                            "jakarta.persistence..",
                            "org.hibernate..",
                            "org.springframework.data..",
                            "org.springframework.security..",
                            "jakarta.servlet.."
                    )
                    .because("Wiki character application query services must depend on ports and contracts rather than persistence, web, or Spring Security internals")
                    .allowEmptyShould(true);
}
