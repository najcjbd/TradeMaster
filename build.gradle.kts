import java.io.File
import java.nio.file.Files
import org.gradle.api.tasks.JavaExec
import org.gradle.jvm.toolchain.JavaLanguageVersion
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("dev.isxander.modstitch.base") version "0.8.5"
}

val minecraft = property("deps.minecraft") as String

// Loom 1.15.5 restricts org.lwjgl to Maven Central (MavenCentralLWJGL), but 26.x pins
// patched "3.4.3-mojang*" LWJGL builds that only Mojang's library repository hosts.
// Pre-register the same repository name with both Central and Mojang as exclusive
// sources for org.lwjgl; Loom skips its own single-repo rule when the name already
// exists, so plain versions come from Central and the patched builds from Mojang.
val lwjglCentral = repositories.maven {
    name = "MavenCentralLWJGL"
    url = uri("https://repo.maven.apache.org/maven2/")
    content { includeGroup("org.lwjgl") }
}
val lwjglMojang = repositories.maven {
    name = "MojangLWJGL"
    url = uri("https://libraries.minecraft.net/")
    content { includeGroup("org.lwjgl") }
}
repositories.exclusiveContent {
    forRepositories(lwjglCentral, lwjglMojang)
    filter { includeGroup("org.lwjgl") }
}

// Java floor the generated metadata must declare per game generation.
val javaFloor = when {
    minecraft == "1.18.2" || minecraft == "1.19.2" || minecraft == "1.20.1" -> 17
    minecraft.startsWith("1.21") -> 21
    else -> 25
}

fun prop(name: String, consumer: (String) -> Unit) {
    (findProperty(name) as? String?)?.let(consumer)
}

modstitch {
    minecraftVersion = minecraft

    // Access widener. Authored once in the "named" (Mojmap) namespace; Modstitch
    // converts it to the per-loader/version format and namespace (intermediary for the
    // remapped <=1.21.11 Fabric targets, AT for Forge/NeoForge) and appends the
    // "accessWidener" entry to fabric.mod.json.
    classTweaker.set(rootProject.layout.projectDirectory.file("src/main/accesswidener/trade-master.accesswidener"))
    classTweakerName.set("trade-master.accesswidener")

    // Mixin config (declared in fabric.mod.json by Modstitch) + its refmap per target.
    mixin {
        addMixinsToModManifest.set(true)
        configs.register("trade-master") {
            config.set("trade-master.mixins.json")
            side.set(CLIENT)
        }
        registerSourceSet(sourceSets.getByName("main"), "trade-master.refmap.json")
    }

    metadata {
        modId = "trade-master"
        modName = "Trade Master"
        modVersion = "1.0.0"
        modGroup = "dev.trademaster"
        modAuthor = "mknbt"
        modLicense = "GPL-3.0"
        modDescription = "Fully configurable librarian enchantment-book rerolling pipeline."

        // fabric.mod.json pins the EXACT Minecraft version and the node's loader/API
        // floors: each jar is built against one game version, so a different one must
        // not be loaded with it.
        replacementProperties.put("minecraft_version", minecraft)
        prop("deps.fabric_loader") { replacementProperties.put("fabric_loader_version", it) }
        prop("deps.fabric_api") { replacementProperties.put("fabric_api_version", it.substringBefore('+')) }
        prop("deps.malilib") { replacementProperties.put("malilib_min_version", it) }
        replacementProperties.put("java_version", javaFloor.toString())
    }

    // Fabric Loom (Fabric targets).
    loom {
        fabricLoaderVersion = property("deps.fabric_loader") as String
    }

    // ModDevGradle (NeoForge >=1.20.2, Forge <=1.20.1). Each target sets only its own
    // version property, so the other stays unset and unused for that target.
    moddevgradle {
        prop("deps.neoforge") { neoForgeVersion = it }
        prop("deps.forge") { forgeVersion = it }
        defaultRuns()
    }
}

// Stonecutter loader constants, matched from the target name suffix (e.g. "26.2-fabric").
stonecutter {
    constants.match(name.split("-")[1], "fabric", "neoforge", "forge", "vanilla")

    // Global rename: Mojang renamed ResourceLocation -> Identifier at 26.1 (the
    // unobfuscation release). Source is written with ResourceLocation; rewrite it for
    // 26.1+ so a single codebase compiles on 1.16.5..26.3.
    replacements.string(current.parsed >= "26.1") {
        replace("ResourceLocation", "Identifier")

        // 26.1 also moved the Villager* classes into the npc.villager subpackage. The
        // source is written with the earlier package; longest class names first, since
        // "…npc.Villager" is a prefix of "…npc.VillagerData" and "…npc.VillagerType".
        replace("net.minecraft.world.entity.npc.VillagerProfession", "net.minecraft.world.entity.npc.villager.VillagerProfession")
        replace("net.minecraft.world.entity.npc.VillagerDataHolder", "net.minecraft.world.entity.npc.villager.VillagerDataHolder")
        replace("net.minecraft.world.entity.npc.VillagerData", "net.minecraft.world.entity.npc.villager.VillagerData")
        replace("net.minecraft.world.entity.npc.VillagerType", "net.minecraft.world.entity.npc.villager.VillagerType")
        replace("net.minecraft.world.entity.npc.AbstractVillager", "net.minecraft.world.entity.npc.villager.AbstractVillager")
        replace("net.minecraft.world.entity.npc.Villager", "net.minecraft.world.entity.npc.villager.Villager")

        // 26.1 reworked the client render surface. The source is written with the earlier
        // type name, text method and render method names; all are mapped for 26.1+. The one
        // exception is AbstractSelectionList$Entry, whose 26.1 method (extractContent) also
        // changed SIGNATURE, so it is gated per file instead of by replacement here.
        replace("GuiGraphics", "GuiGraphicsExtractor")
        replace("drawString(", "text(")
        replace("renderWidget(", "extractWidgetRenderState(")
        replace("renderListBackground(", "extractListBackground(")
        replace("renderListSeparators(", "extractListSeparators(")
        replace("renderPanorama(", "extractPanorama(")
        replace("renderMenuBackground(", "extractMenuBackground(")
        replace("renderBackground(", "extractBackground(")
        replace("render(", "extractRenderState(")
    }
}

// Dev runs must use the JVM the target Minecraft generation supports; Gradle itself
// still runs on 25 because Modstitch requires it.
tasks.matching { it.name == "runClient" }.configureEach {
    if (this is JavaExec) {
        // Gradle itself must run on 25 (Modstitch), but each Minecraft generation needs
        // its own JVM: 1.18-1.20 -> 17, 1.21.x -> 21, 26.x -> 25.
        val target = when {
            minecraft == "1.18.2" || minecraft == "1.19.2" || minecraft == "1.20.1" -> 17
            minecraft.startsWith("1.21") -> 21
            else -> 25
        }
        javaLauncher.set(javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(target))
        })
    }
}

dependencies {
    modstitch.loom {
        modstitchModImplementation("net.fabricmc.fabric-api:fabric-api:${property("deps.fabric_api")}")
        // optional Mod Menu integration: compile against the per-node API version and
        // provide it in the dev runtime, but never bundle it into the released jar
        prop("deps.modmenu") {
            modstitchModImplementation("maven.modrinth:modmenu:$it")
        }
        // optional maLiLib integration: compile against the node's minimum version; the
        // released jar only "recommends" it and the adapter is loaded reflectively
        prop("deps.malilib") {
            modstitchModImplementation("maven.modrinth:malilib:$it")
        }
    }

    // Shared, version-gated tests run on EVERY target's `test` task: this is how a
    // per-version API/behaviour regression is caught at build time.
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

// Loom's arm64 native processor requests a natives-linux-arm64 artifact for every
// LWJGL module; Mojang does not publish one for the patched 26.x freetype build,
// which breaks runtime/test/gametest classpaths on Linux arm64. Substitute the plain
// LWJGL FreeType build (same version line, has the arm64 native) for those dev
// runtimes only; the shipped mod bundles no LWJGL and desktop targets are unaffected.
if (minecraft.startsWith("26.")) {
    val plainFreetypeVersion = if (minecraft == "26.3") "3.4.3" else "3.4.1"
    configurations.matching {
        it.name == "runtimeClasspath" || it.name == "testRuntimeClasspath" || it.name == "gametestRuntimeClasspath"
    }.configureEach {
        if (System.getProperty("os.name").lowercase().contains("linux")
                && System.getProperty("os.arch") in listOf("aarch64", "arm64")) {
            resolutionStrategy.dependencySubstitution {
                substitute(module("org.lwjgl:lwjgl-freetype"))
                    .using(module("org.lwjgl:lwjgl-freetype:$plainFreetypeVersion"))
            }
        }
    }
}

// Mixin's compatibilityLevel must match the Java generation of each node (JAVA_17 on
// 1.18-1.20, JAVA_21 on 1.21.x, JAVA_25 on 26.x); the shared resource file cannot hold
// three values, so stamp it during resource processing.
tasks.named("processResources") {
    doLast {
        // 1.18.2 has no ClientLevel.getBlockStatePredictionHandler: its access widener
        // entry would be an unresolved member (Loom leaves the name/return type unmapped)
        if (minecraft == "1.18.2") {
            val aw = layout.buildDirectory.file("resources/main/trade-master.accesswidener").get().asFile
            if (aw.exists()) {
                val lines = aw.readLines().filterNot { it.contains("getBlockStatePredictionHandler") }
                aw.writeText(lines.joinToString("\n") + "\n")
            }
        }
        val f = layout.buildDirectory.file("resources/main/trade-master.mixins.json").get().asFile
        if (f.exists()) {
            val text = f.readText()
            val stamped = text.replace(
                    Regex("\"compatibilityLevel\"\\s*:\\s*\"JAVA_[0-9]+\""),
                    "\"compatibilityLevel\": \"JAVA_$javaFloor\"")
            if (stamped != text) f.writeText(stamped)
        }
    }
}

// Fabric Loader 0.16.x (every target <=1.21.8) only understands the classic access-widener
// header, while Loom 1.15 writes the newer "classTweaker v1" form. The entry syntax is the
// same, so rewrite just the header in the final jar for those targets (26.x uses Loader
// 0.19.3, which accepts classTweaker as-is).
val nodeLoaderVersion = findProperty("deps.fabric_loader") as? String
// Fabric Loader 0.16.x cannot parse Modstitch's classTweaker v1 header in the DEV run
// either (the final-jar rewrite below only fixed the released jar). Rewrite the
// processed resource so runClient sees the legacy accessWidener header too.
if (modstitch.isLoom && nodeLoaderVersion != null && nodeLoaderVersion.startsWith("0.16")) {
    tasks.named("processResources") {
        doLast {
            val f = layout.buildDirectory.file("resources/main/trade-master.accesswidener").get().asFile
            if (f.exists()) {
                val text = f.readText()
                if (text.startsWith("classTweaker")) {
                    f.writeText(text.replaceFirst(Regex("^classTweaker\\s+v1\\s+"), "accessWidener v2 "))
                }
            }
        }
    }
}
if (modstitch.isLoom && nodeLoaderVersion != null && nodeLoaderVersion.startsWith("0.16")) {
    modstitch.finalJarTask.configure {
        doLast {
            val jarFile = archiveFile.get().asFile
            val tmp = File(jarFile.parentFile, jarFile.name + ".awtmp")
            ZipFile(jarFile).use { zin ->
                ZipOutputStream(tmp.outputStream()).use { zout ->
                    for (entry in zin.entries()) {
                        val data = zin.getInputStream(entry).use { it.readBytes() }
                        // keep the original timestamp/extra/comment (but not size/CRC:
                        // the AW entry's bytes change, and stale sizes make the rewrite
                        // fail) — a bare new ZipEntry(name) stamps "now" and makes every
                        // rebuild of a Loader-0.16 target produce a different jar hash
                        val out = ZipEntry(entry.name)
                        out.time = entry.time
                        out.comment = entry.comment
                        out.extra = entry.extra
                        zout.putNextEntry(out)
                        if (entry.name == "trade-master.accesswidener") {
                            var text = String(data, Charsets.UTF_8)
                            if (minecraft == "1.18.2") {
                                text = text.lines()
                                        .filterNot { it.contains("getBlockStatePredictionHandler") }
                                        .joinToString("\n") + "\n"
                            }
                            zout.write(text.replaceFirst(Regex("^classTweaker\\s+v1\\s+"), "accessWidener v2 ")
                                    .toByteArray(Charsets.UTF_8))
                        } else {
                            zout.write(data)
                        }
                        zout.closeEntry()
                    }
                }
            }
            Files.move(tmp.toPath(), jarFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
