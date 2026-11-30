package eu.wohlben.qits.githost;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import eu.wohlben.qits.archrules.IdRules;

/**
 * The platform's shared ArchUnit rules over this repository's classes (qits-2910): refuses {@code
 * UUID.randomUUID()} outside a method annotated {@code @RandomUuid}, since new ids are minted
 * UUIDv7 with {@code Ids.newId()}. {@code eu.wohlben.qits.githost} covers {@code git-storage}
 * ({@code eu.wohlben.qits.githost.storage}) and {@code githost-events} ({@code
 * eu.wohlben.qits.githost.events}) as sub-packages, both compile-time dependencies of this
 * module, which neither of those modules can see of the other.
 */
@AnalyzeClasses(
    packages = "eu.wohlben.qits.githost",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchRulesTest {

  @ArchTest static final ArchTests IDS = ArchTests.in(IdRules.class);
}
