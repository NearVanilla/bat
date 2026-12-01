dependencies {
    compileOnly(libs.velocity.api)
    annotationProcessor(libs.velocity.api)

    compileOnly(libs.luckperms)
    // Provided by Velocity; used to keep backend servers from resetting tab list names.
    compileOnly(libs.netty.transport)

    implementation(libs.cloud.velocity)
    implementation(libs.cloud.annotations)
    implementation(libs.configurate.hocon)
}

tasks {
    build {
        dependsOn(named("shadowJar"))
    }

    compileJava {
        sourceCompatibility = "25"
        targetCompatibility = "25"

        // Suppress annotation processing warnings
        options.compilerArgs.add("-Xlint:-processing")
    }

    shadowJar {
        enableAutoRelocation = true
        relocationPrefix = "${rootProject.property("group")}.${rootProject.property("name").toString().lowercase()}.lib"
        minimize()
        archiveClassifier.set("")
        // Exclude duplicate meta files to fix remap errors
        exclude("META-INF/LICENSE")
        exclude("META-INF/NOTICE")
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
}
