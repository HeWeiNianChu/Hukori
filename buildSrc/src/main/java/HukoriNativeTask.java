import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.*;
import org.gradle.process.ExecOperations;

/** Portable Gradle cache entries; mutable Cargo/build outputs stay task-owned. */
@CacheableTask
public abstract class HukoriNativeTask extends DefaultTask {
    @Inject protected abstract ExecOperations getExecOperations();
    @Input public abstract Property<String> getKind();
    @Input public abstract ListProperty<String> getAbis();
    @Input public abstract Property<Integer> getApi();
    @Input public abstract MapProperty<String, String> getNativeEnvironment();
    @Input public abstract MapProperty<String, String> getToolIdentity();
    @InputFiles @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSourceInputs();
    @InputFiles @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getToolInputs();
    @OutputDirectory public abstract DirectoryProperty getOutputDirectory();
    @LocalState public abstract DirectoryProperty getCargoDirectory();
    @Internal public abstract DirectoryProperty getWorkspace();
    @Internal public abstract Property<Boolean> getCacheEnabled();
    @Input public abstract Property<Boolean> getCacheSafe();
    @Internal public abstract Property<String> getPython();
    @Internal public abstract Property<String> getNdk();
    @Internal public abstract Property<String> getCargo();
    @Internal public abstract Property<String> getRustc();

    public HukoriNativeTask() {
        getOutputs().cacheIf("Explicit measured native cache; complete known input identity", task ->
            getCacheEnabled().get() && getCacheSafe().get());
        // Unknown Cargo/flag inputs must not be mistaken for unchanged native outputs.
        getOutputs().upToDateWhen(task -> getCacheSafe().get());
    }

    @TaskAction public void build() {
        File root = getWorkspace().get().getAsFile();
        Map<String, String> environment = new LinkedHashMap<>(getNativeEnvironment().get());
        // Execution-only lease identity is not a compiler/cache input. Gradle's
        // current invocation environment is forwarded, never frozen in a cache key.
        String lease = System.getenv("HUKORI_BUILD_JOB");
        if (lease != null) environment.put("HUKORI_BUILD_JOB", lease);
        List<String> command = new ArrayList<>(List.of(getPython().get(),
            new File(root, "scripts/build_native.py").getAbsolutePath(),
            "--kind", getKind().get(), "--abis", String.join(",", getAbis().get()),
            "--api", getApi().get().toString(), "--ndk", getNdk().get(),
            "--output", getOutputDirectory().get().getAsFile().getAbsolutePath(),
            "--cargo-target", getCargoDirectory().get().getAsFile().getAbsolutePath()));
        if (getCacheSafe().get()) command.add("--portable-paths");
        if (getKind().get().equals("lmdb")) {
            command.addAll(List.of("--cargo", getCargo().get(), "--rustc", getRustc().get()));
        }
        getExecOperations().exec(spec -> {
            spec.setWorkingDir(root);
            spec.setEnvironment(environment);
            spec.commandLine(command);
        }).assertNormalExitValue();
    }
}
