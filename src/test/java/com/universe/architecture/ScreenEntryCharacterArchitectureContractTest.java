package com.universe.architecture;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.infrastructure.persistence.ScreenEntryCharacterJpaEntity;
import com.universe.screen.infrastructure.persistence.ScreenEntryCharacterPersistenceAdapter;
import com.universe.screen.infrastructure.persistence.ScreenEntryJpaEntity;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OneToOne;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;

/**
 * Focused architecture contract rules for K1B Screen entry–character domain and persistence foundation.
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
}
