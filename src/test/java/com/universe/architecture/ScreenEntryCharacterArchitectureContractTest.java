package com.universe.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.universe.screen.application.dto.ScreenWikiCharacterAdminDiagnosticDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterDiagnosticState;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenWikiCharacterAdminPort;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import com.universe.screen.application.usecase.GetAdminScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.GetPublicScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.GetPublicScreenTitleCharactersUseCase;
import com.universe.screen.application.usecase.PublicScreenCharacterSnapshotReader;
import com.universe.screen.application.usecase.ReplaceScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.ScreenEntryCharacterReplacementTxExecutor;
import com.universe.screen.application.usecase.ScreenEntryCharacterSnapshotReader;
import com.universe.screen.application.usecase.SearchScreenAdminWikiCharactersUseCase;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.entry.admin.AdminScreenEntryCharacterController;
import com.universe.screen.entry.web.PublicScreenCharacterController;
import com.universe.screen.infrastructure.persistence.ScreenEntryCharacterJpaEntity;
import com.universe.screen.infrastructure.persistence.ScreenEntryCharacterPersistenceAdapter;
import com.universe.screen.infrastructure.persistence.ScreenEntryJpaEntity;
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterAdminAdapter;
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterPublicAdapter;
import com.universe.wiki.contracts.interfaces.WikiCharacterAdminContract;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;

/**
 * Focused architecture contract rules for K1B/K1C Screen entry–character domain, persistence,
 * cross-context Wiki integration, and Admin application workflows.
 */
@AnalyzeClasses(packages = "com.universe", importOptions = {ImportOption.DoNotIncludeTests.class})
public class ScreenEntryCharacterArchitectureContractTest {

    @ArchTest
    public static final ArchRule screenEntryCharacterDomainMustRemainPureJavaAndIndependentOfWikiAndMedia =
            noClasses()
                    .that().haveFullyQualifiedName(ScreenEntryCharacter.class.getName())
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.wiki..",
                            "com.universe.media..",
                            "com.universe.screen.application..",
                            "com.universe.screen.infrastructure..",
                            "com.universe.screen.entry..",
                            "jakarta.persistence..",
                            "org.hibernate..",
                            "org.springframework.."
                    )
                    .because("ScreenEntryCharacter must remain pure Java referencing Wiki strictly via scalar UUID")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule screenEntryCharacterRepositoryPortMustNotLeakJpaOrDependOnWikiOrMedia =
            noClasses()
                    .that().haveFullyQualifiedName(ScreenEntryCharacterRepositoryPort.class.getName())
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.screen.infrastructure..",
                            "com.universe.wiki..",
                            "com.universe.media..",
                            "jakarta.persistence..",
                            "org.hibernate..",
                            "org.springframework.data.."
                    )
                    .because("ScreenEntryCharacterRepositoryPort must remain a Screen-local application port free of JPA, Wiki, and Media dependencies")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule screenEntryCharacterPersistenceMustNotDependOnWikiOrMedia =
            noClasses()
                    .that().haveFullyQualifiedName(ScreenEntryCharacterJpaEntity.class.getName())
                    .or().haveFullyQualifiedName(ScreenEntryCharacterPersistenceAdapter.class.getName())
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.wiki..",
                            "com.universe.media.."
                    )
                    .because("Screen character persistence must never depend on Wiki or Media entities, repositories, or contracts")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule screenEntryAndCharacterEntitiesMustNotIntroduceOrmRelationships =
            noFields()
                    .that().areDeclaredIn(ScreenEntryJpaEntity.class)
                    .or().areDeclaredIn(ScreenEntryCharacterJpaEntity.class)
                    .should().beAnnotatedWith(OneToMany.class)
                    .orShould().beAnnotatedWith(ManyToMany.class)
                    .orShould().beAnnotatedWith(ManyToOne.class)
                    .orShould().beAnnotatedWith(OneToOne.class)
                    .because("ScreenEntry and ScreenEntryCharacter must preserve scalar-ID persistence with zero eager or cross-context JPA relationships");

    @ArchTest
    public static final ArchRule screenWikiInfrastructureMustOnlyDependOnWikiContractsAndNeverTouchMediaOrWikiInternals =
            noClasses()
                    .that().resideInAPackage("com.universe.screen.infrastructure.wiki..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.wiki.domain..",
                            "com.universe.wiki.application..",
                            "com.universe.wiki.infrastructure..",
                            "com.universe.wiki.entry..",
                            "com.universe.media..",
                            "jakarta.persistence..",
                            "org.hibernate..",
                            "org.springframework.data.."
                    )
                    .because("Screen Wiki adapters must interact exclusively through com.universe.wiki.contracts.. and never access Wiki internals, Wiki persistence, or Media directly")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule screenMustNeverDependOnWikiInternals =
            noClasses()
                    .that().resideInAPackage("com.universe.screen..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.wiki.domain..",
                            "com.universe.wiki.application..",
                            "com.universe.wiki.infrastructure..",
                            "com.universe.wiki.entry.."
                    )
                    .because("All Screen packages must interact with Wiki strictly through com.universe.wiki.contracts.. via infrastructure adapters")
                    .allowEmptyShould(true);

    @ArchTest
    public static final ArchRule screenWikiPublicBoundaryMustStaySeparateFromAdminBoundary =
            noClasses()
                    .that().haveFullyQualifiedName(ScreenWikiCharacterPublicPort.class.getName())
                    .or().haveFullyQualifiedName(ScreenWikiCharacterPublicAdapter.class.getName())
                    .should().dependOnClassesThat().haveFullyQualifiedName(WikiCharacterAdminContract.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(ScreenWikiCharacterAdminPort.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(ScreenWikiCharacterAdminDiagnosticDTO.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(ScreenWikiCharacterDiagnosticState.class.getName())
                    .because("Screen's public published-only Wiki character port and adapter must remain strictly separated from Admin validation and diagnostic capabilities");

    @ArchTest
    public static final ArchRule screenWikiAdminAdapterMustStaySeparateFromPublicWikiContract =
            noClasses()
                    .that().haveFullyQualifiedName(ScreenWikiCharacterAdminAdapter.class.getName())
                    .should().dependOnClassesThat().haveFullyQualifiedName(WikiCharacterPublicContract.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(ScreenWikiCharacterPublicPort.class.getName())
                    .because("ScreenWikiCharacterAdminAdapter must delegate strictly to WikiCharacterAdminContract and never perform public Media portrait lookups");

    @ArchTest
    public static final ArchRule screenCharacterApplicationUseCasesMustStayDecoupledFromWikiMediaSecurityAndPersistence =
            noClasses()
                    .that().haveFullyQualifiedName(ScreenEntryCharacterSnapshotReader.class.getName())
                    .or().haveFullyQualifiedName(PublicScreenCharacterSnapshotReader.class.getName())
                    .or().haveFullyQualifiedName(SearchScreenAdminWikiCharactersUseCase.class.getName())
                    .or().haveFullyQualifiedName(GetAdminScreenEntryCharactersUseCase.class.getName())
                    .or().haveFullyQualifiedName(GetPublicScreenTitleCharactersUseCase.class.getName())
                    .or().haveFullyQualifiedName(GetPublicScreenEntryCharactersUseCase.class.getName())
                    .or().haveFullyQualifiedName(ScreenEntryCharacterReplacementTxExecutor.class.getName())
                    .or().haveFullyQualifiedName(ReplaceScreenEntryCharactersUseCase.class.getName())
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.wiki..",
                            "com.universe.media..",
                            "com.universe.screen.infrastructure..",
                            "com.universe.screen.entry..",
                            "org.springframework.security..",
                            "jakarta.persistence..",
                            "org.hibernate..",
                            "org.springframework.data..",
                            "jakarta.servlet.."
                    )
                    .because("Screen character application use cases and transaction collaborators must remain pure application layer components decoupled from Wiki, Media, Spring Security, web, and JPA persistence");

    @ArchTest
    public static final ArchRule adminScreenEntryCharacterControllerMustRemainThinAndFreeOfPersistenceWikiAndMedia =
            noClasses()
                    .that().haveFullyQualifiedName(AdminScreenEntryCharacterController.class.getName())
                    .or().haveFullyQualifiedName(PublicScreenCharacterController.class.getName())
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "com.universe.screen.infrastructure..",
                            "com.universe.wiki..",
                            "com.universe.media..",
                            "jakarta.persistence..",
                            "org.hibernate..",
                            "org.springframework.data.."
                    )
                    .because("Screen character entry controllers must remain thin controllers delegating strictly to Screen application use cases");

    @ArchTest
    public static final ArchRule publicScreenCharacterPathsMustNeverAccessAdminDiagnosticsOrAdminPorts =
            noClasses()
                    .that().haveFullyQualifiedName(PublicScreenCharacterSnapshotReader.class.getName())
                    .or().haveFullyQualifiedName(GetPublicScreenTitleCharactersUseCase.class.getName())
                    .or().haveFullyQualifiedName(GetPublicScreenEntryCharactersUseCase.class.getName())
                    .or().haveFullyQualifiedName(PublicScreenCharacterController.class.getName())
                    .should().dependOnClassesThat().haveFullyQualifiedName(WikiCharacterAdminContract.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(ScreenWikiCharacterAdminPort.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(ScreenWikiCharacterAdminDiagnosticDTO.class.getName())
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(ScreenWikiCharacterDiagnosticState.class.getName())
                    .because("Public Screen character paths must resolve published-only public Wiki contracts and never access Admin diagnostics");
}
