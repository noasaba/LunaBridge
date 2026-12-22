plugins {
    `java-library`
}

val jdaVersion = project.property("jdaVersion").toString()
val lunaChatApiVersion = project.property("lunaChatApiVersion").toString()
val configuredLunaChatApiJar = providers.gradleProperty("lunaChatApiJar").orNull
val siblingLunaChatApiJar = rootProject.file("../LunaChat/lunachat-api/target/lunachat-api-$lunaChatApiVersion.jar")
    .takeIf { it.isFile }?.absolutePath
val lunaChatApiJar = configuredLunaChatApiJar ?: siblingLunaChatApiJar

dependencies {
    if (lunaChatApiJar == null) compileOnly("com.github.ucchyocean:lunachat-api:$lunaChatApiVersion")
    else compileOnly(files(lunaChatApiJar))
    testCompileOnly(if (lunaChatApiJar == null) "com.github.ucchyocean:lunachat-api:$lunaChatApiVersion" else files(lunaChatApiJar))
    testRuntimeOnly(if (lunaChatApiJar == null) "com.github.ucchyocean:lunachat-api:$lunaChatApiVersion" else files(lunaChatApiJar))
    implementation("net.dv8tion:JDA:$jdaVersion")
}
