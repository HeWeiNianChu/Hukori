package com.hewei.hukori.validation;

import android.app.Instrumentation;
import android.app.Activity;
import android.content.*;
import android.os.*;
import org.json.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;

/** Exercises the installed, minified APK through stable product boundaries. */
public final class HukoriInstrumentation extends Instrumentation {
    private boolean miuixPerformanceCheck;
    private boolean miuixPerformanceAdjacent;
    private boolean miuixPerformanceDiagnostics;
    private static final String PERFORMANCE_BASE = "com.hewei.hukori.miuixperfbasehewei.editorcheck";
    private static final String PERFORMANCE_CURRENT = "com.hewei.hukori.miuixperfcurrenthewei.editorcheck";
    private static boolean isPerformancePackage(String name) {
        return PERFORMANCE_BASE.equals(name) || PERFORMANCE_CURRENT.equals(name);
    }
    private String applicationSetsRecovery;
    private String applicationSetsRecoveryToken;
    private boolean applicationSetsCheck;
    private boolean shortcutContracts;
    private boolean variableNfcContracts;
    private boolean variableShortcutUi;
    private boolean miuixMigrationCheck;
    private boolean miuixImeCheck;
    private boolean miuixImeLandscape;
    private boolean externalTriggerCheck;
    private boolean externalTriggerUiOnly;
    private boolean deviceInteractionsUiCheck;
    private boolean capabilityBatchUiCheck;
    private String capabilityBatchUiStage;
    private boolean capabilityBatchOwnedCheck;
    private String capabilityBatchOwnedStage;
    private boolean applicationActionsUiCheck;
    private boolean applicationServicesUiCheck;
    private String applicationServicesUiPhase;
    private boolean touchIdleUiCheck;
    private boolean sensorControlsUiCheck;
    private boolean systemBarsCheck;
    private boolean actionConditionAuditCheck;
    private boolean systemControlsCheck;
    private boolean connectivityCheck;
    private boolean connectivityBenchmarkCheck;
    private boolean flowActionsCheck;
    private boolean executionDomainsCheck;
    private Bundle applicationDomainSystemArgs;
    private Bundle applicationDirectorySystemArgs;
    private Bundle capabilityTextSystemArgs;
    private boolean executionDomainsEditorOnly;
    private boolean flowEditorOnly;
    private boolean sqlDatabaseCheck;
    private boolean screenContentCheck;
    private boolean screenConnectionCheck;
    private boolean screenshotActionCheck;
    private boolean screenshotBridgeCheck;
    private boolean screenshotOptionsUiOnly;
    private boolean inputActionsCheck;
    private boolean inputPipelineCheck;
    private boolean inputGestureTimingCheck;
    private boolean privacyUsageCheck;
    private boolean inputPanelCheck;
    private boolean dialogCheck;
    private boolean runtimeWindowsOnly;
    private boolean runtimeUiLockedFixture;
    private boolean notificationCheck;
    private boolean inputUiCheck;
    private boolean mishkaUiCheck;
    private boolean uiCorrectionCheck;
    private String uiCompletionPart;
    private boolean isCompletionEditor(String packageName) {
        return "com.hewei.hukori.completion.editorcheck".equals(packageName)
                || (uiCompletionPart != null && "com.hewei.hukori.deviceappcontrols.editorcheck".equals(packageName));
    }
    private boolean mishkaQuick;
    private boolean timeToastCheck;
    private boolean variablesCheck;
    private boolean applicationTriggerCheck;
    private boolean continuousInteractionCheck;
    private Bundle settingsScriptArgs;
    private boolean stateTriggerCheck;
    private boolean deviceTriggerCheck;
    private boolean screenTriggerCheck;
    private boolean screenshotTriggerCheck;
    private boolean telephonyTriggerCheck;
    private boolean telephonySourcesOnly;
    private boolean keyTriggerCheck;
    private boolean nodeConfigurationCheck;
    private boolean pickerUiCheck;
    private boolean motionCheck;
    private String motionPart;
    private boolean uiReview;
    private boolean capabilityCheck;
    private boolean frozenSettingsCheck;
    private boolean editorCheck;
    private boolean workbenchCheck;
    private boolean deviceCapabilitiesCheck;
    private boolean editSessionCheck;
    private boolean editorUiCheck;
    private boolean editorExitCheck;
    private boolean reloadCheck;
    private boolean editorProfile;
    private boolean predictiveBackCheck;
    private boolean libraryCheck;
    private boolean networkCheck;
    private Bundle networkPhysicalArgs;
    private boolean networkReleaseCheck;
    private boolean networkBackgroundCheck;
    private boolean networkRecoveryCheck;
    private boolean networkProviderCheck;
    private Bundle networkProviderArgs;
    private boolean networkTlsCheck;
    private Bundle networkTlsArgs;
    private boolean networkStorageCheck;
    private boolean networkEditorCheck;
    private String networkEditorPart = "base";
    private boolean systemCheck;
    private boolean backendInspect;
    private boolean hookUiCheck;
    private Bundle benchmarkArgs;
    private Object session;
    private Class<?> sessionClass;
    private int passed;
    private int failed;
    private interface Checked { void run() throws Exception; }
    @Override public boolean onException(Object target, Throwable error) {
        if (applicationDirectorySystemArgs != null) {
            ApplicationDirectoryFailures.fatal(this, error);
            return true;
        }
        if (capabilityTextSystemArgs != null) {
            CapabilityTextSystemChecks.fatal(this, error);
            return true;
        }
        return super.onException(target, error);
    }
    @Override public void onCreate(Bundle arguments) {
        if (arguments != null && "true".equals(arguments.getString("miuixPerformanceCheck"))) {
            miuixPerformanceCheck = true;
            miuixPerformanceAdjacent = "true".equals(arguments.getString("miuixPerformanceAdjacent"));
            miuixPerformanceDiagnostics = "true".equals(arguments.getString("miuixPerformanceDiagnostics"));
            super.onCreate(arguments);
            start();
            return;
        }
        if (arguments != null && "true".equals(arguments.getString("applicationDirectoryCheck"))) {
            applicationDirectorySystemArgs = new Bundle(arguments);
            ApplicationDirectoryFailures.install(this);
            try {
                super.onCreate(arguments);
                start();
            } catch (Throwable error) {
                ApplicationDirectoryFailures.finish(this, error);
            }
            return;
        }
        if (arguments != null && "true".equals(arguments.getString("capabilityTextSystemCheck"))) {
            capabilityTextSystemArgs = new Bundle(arguments);
            CapabilityTextSystemChecks.startup(this);
            super.onCreate(arguments);
            start();
            return;
        }
        applicationSetsRecovery = arguments == null ? null : arguments.getString("applicationSetsRecovery");
        applicationSetsRecoveryToken = arguments == null ? null : arguments.getString("applicationSetsRecoveryToken");
        applicationSetsCheck = arguments != null && "true".equals(arguments.getString("applicationSetsCheck"));
        shortcutContracts = arguments != null && "true".equals(arguments.getString("shortcutContracts"));
        variableNfcContracts = arguments != null && "true".equals(arguments.getString("variableNfcContracts"));
        variableShortcutUi = arguments != null && "true".equals(arguments.getString("variableShortcutUi"));
        if (arguments != null && "true".equals(arguments.getString("applicationDomainSystemCheck"))) {
            ApplicationExecutionSystemChecks.startup(this);
            applicationDomainSystemArgs = new Bundle(arguments);
            super.onCreate(arguments);
            start();
            return;
        }
        networkProviderCheck = arguments != null && "true".equals(arguments.getString("networkProviderCheck"));
        networkProviderArgs = networkProviderCheck ? new Bundle(arguments) : null;
        networkTlsCheck = arguments != null && "true".equals(arguments.getString("networkTlsCheck"));
        networkTlsArgs = networkTlsCheck ? new Bundle(arguments) : null;
        networkRecoveryCheck = arguments != null && "true".equals(arguments.getString("networkRecoveryCheck"));
        networkBackgroundCheck = arguments != null && "true".equals(arguments.getString("networkBackgroundCheck"));
        networkReleaseCheck = arguments != null && "true".equals(arguments.getString("networkReleaseCheck"));
        networkCheck = arguments != null && "true".equals(arguments.getString("networkCheck"));
        networkPhysicalArgs = networkCheck && arguments.containsKey("networkPhysicalPeer") ? new Bundle(arguments) : null;
        networkStorageCheck = arguments != null && "true".equals(arguments.getString("networkStorageCheck"));
        networkEditorCheck = arguments != null && "true".equals(arguments.getString("networkEditorCheck"));
        networkEditorPart = arguments == null ? "base" : arguments.getString("networkEditorPart", "base");
        miuixImeCheck = arguments != null && "true".equals(arguments.getString("miuixImeCheck"));
        miuixImeLandscape = arguments == null || !"portrait".equals(arguments.getString("miuixImeOrientation"));
        miuixMigrationCheck = arguments != null && "true".equals(arguments.getString("miuixMigrationCheck"));
        executionDomainsCheck = arguments != null && "true".equals(arguments.getString("executionDomainsCheck"));
        executionDomainsEditorOnly = arguments != null && "true".equals(arguments.getString("executionDomainsEditorOnly"));
        externalTriggerCheck = arguments != null && "true".equals(arguments.getString("externalTriggers"));
        externalTriggerUiOnly = arguments != null && "true".equals(arguments.getString("externalUiOnly"));
        touchIdleUiCheck = arguments != null && "true".equals(arguments.getString("touchIdleUiCheck"));
        applicationServicesUiCheck = arguments != null && "true".equals(arguments.getString("applicationServicesUiCheck"));
        applicationServicesUiPhase = arguments == null ? "all" : arguments.getString("applicationServicesUiPhase", "all");
        applicationActionsUiCheck = arguments != null && "true".equals(arguments.getString("applicationActionsUiCheck"));
        capabilityBatchOwnedCheck = arguments != null && "true".equals(arguments.getString("capabilityBatchOwnedCheck"));
        capabilityBatchOwnedStage = arguments == null ? "full" : arguments.getString("capabilityBatchOwnedStage", "full");
        if (capabilityBatchOwnedCheck) CapabilityBatchOwnedChecks.startup(this);
        capabilityBatchUiCheck = arguments != null && "true".equals(arguments.getString("capabilityBatchUiCheck"));
        capabilityBatchUiStage = arguments == null ? "full" : arguments.getString("capabilityBatchUiStage", "full");
        if (capabilityBatchUiCheck) CapabilityBatchUiChecks.startup(this);
        deviceInteractionsUiCheck = arguments != null && "true".equals(arguments.getString("deviceInteractionsUiCheck"));
        sensorControlsUiCheck = arguments != null && "true".equals(arguments.getString("sensorControlsUiCheck"));
        super.onCreate(arguments);
        flowEditorOnly = arguments != null && "true".equals(arguments.getString("flowEditorOnly"));
        telephonySourcesOnly=arguments!=null&&"true".equals(arguments.getString("telephonySourcesOnly")); keyTriggerCheck=arguments!=null&&"true".equals(arguments.getString("keyTriggerCheck")); telephonyTriggerCheck=arguments!=null&&"true".equals(arguments.getString("telephonyTriggerCheck")); systemBarsCheck=arguments!=null&&"true".equals(arguments.getString("systemBarsCheck")); screenshotBridgeCheck=arguments!=null&&"true".equals(arguments.getString("screenshotBridgeCheck")); screenshotOptionsUiOnly=arguments!=null&&"true".equals(arguments.getString("screenshotOptionsUiOnly")); runtimeWindowsOnly=arguments!=null&&"true".equals(arguments.getString("runtimeWindowsOnly")); runtimeUiLockedFixture=arguments!=null&&"true".equals(arguments.getString("runtimeUiLockedFixture")); inputGestureTimingCheck=arguments!=null&&"true".equals(arguments.getString("inputGestureTimingCheck")); inputPipelineCheck=arguments!=null&&"true".equals(arguments.getString("inputPipelineCheck")); screenshotActionCheck=arguments!=null&&"true".equals(arguments.getString("screenshotActionCheck")); inputActionsCheck=arguments!=null&&"true".equals(arguments.getString("inputActionsCheck")); notificationCheck=arguments!=null&&"true".equals(arguments.getString("notificationCheck")); screenConnectionCheck=arguments!=null&&"true".equals(arguments.getString("screenConnectionCheck")); systemControlsCheck=arguments!=null&&"true".equals(arguments.getString("systemControlsCheck")); actionConditionAuditCheck=arguments!=null&&"true".equals(arguments.getString("actionConditionAuditCheck")); screenshotTriggerCheck=arguments!=null&&"true".equals(arguments.getString("screenshotTriggerCheck")); connectivityBenchmarkCheck=arguments!=null&&"true".equals(arguments.getString("connectivityBenchmarkCheck")); connectivityCheck=arguments!=null&&"true".equals(arguments.getString("connectivityCheck")); uiCompletionPart=arguments!=null&&"true".equals(arguments.getString("uiCompletionCheck"))?arguments.getString("uiCompletionPart","all"):null; sqlDatabaseCheck=arguments!=null&&"true".equals(arguments.getString("sqlDatabaseCheck")); uiCorrectionCheck=arguments!=null&&"true".equals(arguments.getString("uiCorrectionCheck")); mishkaQuick=arguments!=null&&"true".equals(arguments.getString("mishkaQuick")); mishkaUiCheck=arguments!=null&&"true".equals(arguments.getString("mishkaUiCheck")); privacyUsageCheck=arguments!=null&&"true".equals(arguments.getString("privacyUsageCheck")); flowActionsCheck=arguments!=null&&"true".equals(arguments.getString("flowActionsCheck")); screenContentCheck=arguments!=null&&"true".equals(arguments.getString("screenContentCheck")); dialogCheck=arguments!=null&&"true".equals(arguments.getString("dialogCheck")); inputPanelCheck=arguments!=null&&"true".equals(arguments.getString("inputPanelCheck")); timeToastCheck=arguments!=null&&"true".equals(arguments.getString("timeToastCheck")); inputUiCheck=arguments!=null&&"true".equals(arguments.getString("inputUiCheck")); nodeConfigurationCheck=arguments!=null&&"true".equals(arguments.getString("nodeConfigurationCheck")); variablesCheck=arguments!=null&&"true".equals(arguments.getString("variablesCheck")); continuousInteractionCheck=arguments!=null&&"true".equals(arguments.getString("continuousInteractionCheck")); settingsScriptArgs=arguments!=null&&"true".equals(arguments.getString("settingsScriptCheck"))?arguments:null; applicationTriggerCheck=arguments!=null&&"true".equals(arguments.getString("applicationTriggerCheck")); screenTriggerCheck=arguments!=null&&"true".equals(arguments.getString("screenTriggerCheck")); deviceTriggerCheck=arguments!=null&&"true".equals(arguments.getString("deviceTriggerCheck")); pickerUiCheck=arguments!=null&&"true".equals(arguments.getString("pickerUiCheck")); stateTriggerCheck=arguments!=null&&"true".equals(arguments.getString("stateTriggerCheck")); motionCheck=arguments!=null&&"true".equals(arguments.getString("motionCheck")); motionPart=arguments==null?"all":arguments.getString("motionPart","all"); deviceCapabilitiesCheck=arguments!=null&&"true".equals(arguments.getString("deviceCapabilitiesCheck")); workbenchCheck=arguments!=null&&"true".equals(arguments.getString("workbenchCheck")); editorExitCheck=arguments!=null&&"true".equals(arguments.getString("editorExitCheck")); editSessionCheck=arguments!=null&&"true".equals(arguments.getString("editSessionCheck")); capabilityCheck=arguments!=null&&"true".equals(arguments.getString("capabilityCheck")); frozenSettingsCheck=arguments!=null&&"true".equals(arguments.getString("frozenSettingsCheck")); editorUiCheck=arguments!=null&&"true".equals(arguments.getString("editorUiCheck")); editorProfile=arguments!=null&&"true".equals(arguments.getString("editorProfile")); reloadCheck=arguments!=null&&"true".equals(arguments.getString("reloadCheck")); editorCheck=arguments!=null&&"true".equals(arguments.getString("editorCheck")); predictiveBackCheck=arguments!=null&&"true".equals(arguments.getString("predictiveBackCheck")); benchmarkArgs=arguments!=null&&"true".equals(arguments.getString("libraryBenchmark"))?arguments:null; hookUiCheck=arguments!=null&&"true".equals(arguments.getString("hookUiCheck")); backendInspect=arguments!=null&&"true".equals(arguments.getString("backendInspect")); systemCheck = arguments != null && "true".equals(arguments.getString("systemCheck")); libraryCheck = arguments != null && "true".equals(arguments.getString("libraryCheck")); uiReview = arguments != null && "true".equals(arguments.getString("uiReview")); start(); }
    @Override public void callApplicationOnCreate(android.app.Application application) {
        if (application.getPackageName().equals("com.hewei.hukori.applicationsetshewei.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "application-sets-uncaught.txt").toPath(), android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if (shortcutContracts || variableNfcContracts) {
            // Pure owned-process contracts must not initialize Repository/framework IPC.
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                try {
                    java.nio.file.Files.write(new java.io.File(application.getCacheDir(),
                        "hukori-variable-shortcut-uncaught.txt").toPath(),
                        android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
            return;
        }
        if (variableShortcutUi) VariableShortcutUiChecks.startup(this);
        if (((networkCheck || networkStorageCheck || networkReleaseCheck || networkBackgroundCheck || networkRecoveryCheck || networkProviderCheck || networkTlsCheck) && (application.getPackageName().equals("com.hewei.hukori") || NetworkReleaseChecks.ownedPackage(application.getPackageName()))) ||
                (networkEditorCheck && NetworkReleaseChecks.ownedPackage(application.getPackageName()))) {
            // Install before Application.onCreate, so original startup code cannot enter
            // RuntimeInit's crash-report path for an owned instrumentation failure.
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                recordNetworkStartupFailure(application, error);
                Runtime.getRuntime().halt(2);
            });
            try { super.callApplicationOnCreate(application); }
            catch (Throwable error) {
                recordNetworkStartupFailure(application, error);
                Bundle result = new Bundle();
                result.putString("stream", "HUKORI_NETWORK application_startup_failed=1\n" + android.util.Log.getStackTraceString(error));
                finish(Activity.RESULT_CANCELED, result);
                Runtime.getRuntime().halt(2);
            }
            return;
        }
        if (nodeConfigurationCheck && NodeConfigurationUiChecks.isSystemStatePackage(application.getPackageName())) {
            // Keep owned fixture failures local instead of entering system-provider crash reporting.
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(java.io.File.createTempFile("node-config-uncaught-" + System.currentTimeMillis() + "-", ".txt", application.getCacheDir()).toPath(), android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if (touchIdleUiCheck) TouchIdleUiChecks.startup(this);
        if (deviceInteractionsUiCheck) DeviceInteractionUiChecks.startup(this);
        if (applicationActionsUiCheck) ApplicationActionUiChecks.startup(this);
        if (executionDomainsCheck) HukoriDomainDeviceChecks.startup(this);
        if (applicationServicesUiCheck) ApplicationServiceUiChecks.startup(this);
        if (sensorControlsUiCheck) SensorControlUiChecks.startup(this);
        if(systemBarsCheck)SystemBarUiChecks.startup(this);
        if (pickerUiCheck && (application.getPackageName().equals(CapabilityPickerUiChecks.AVAILABILITY_PACKAGE) || application.getPackageName().equals(CapabilityPickerUiChecks.FLOW_REVIEW_PACKAGE))) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "trigger-catalog-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if ((miuixPerformanceCheck && isPerformancePackage(application.getPackageName())) || (miuixMigrationCheck || miuixImeCheck || uiCompletionPart!=null || editorUiCheck || editorExitCheck) && (PERFORMANCE_CURRENT.equals(application.getPackageName()) || application.getPackageName().equals("com.hewei.hukori.miuix.editorcheck") || application.getPackageName().equals("com.hewei.hukori.miuixbeta03.editorcheck") || (application.getPackageName().equals("com.hewei.hukori.miuixoverhaul.editorcheck") || application.getPackageName().equals("com.hewei.hukori.miuixoverhaulhewei.editorcheck")))) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "miuix-startup-failure.txt").toPath(), android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if (dialogCheck && application.getPackageName().equals("com.hewei.hukori.runtimeui.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "runtime-ui-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if (screenConnectionCheck && application.getPackageName().equals("com.hewei.hukori.screenrecovery.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "screen-recovery-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if(systemControlsCheck)SystemControlsChecks.startup(this);
        if(actionConditionAuditCheck)ActionConditionAuditChecks.startup(this);
        if (externalTriggerCheck && (application.getPackageName().equals("com.hewei.hukori.external.editorcheck") || application.getPackageName().equals("com.hewei.hukori.externalaudit.editorcheck"))) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "external-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if (keyTriggerCheck && application.getPackageName().equals("com.hewei.hukori.keys.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "keys-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if (screenshotTriggerCheck && application.getPackageName().equals("com.hewei.hukori.screenshot.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "screenshot-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if ((connectivityCheck || connectivityBenchmarkCheck) && (application.getPackageName().equals("com.hewei.hukori.connectivity.editorcheck") || application.getPackageName().equals("com.hewei.hukori.connectivityreuse.editorcheck"))) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "connectivity-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if (privacyUsageCheck && application.getPackageName().equals("com.hewei.hukori.privacy.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "privacy-ui-uncaught.txt").toPath(), android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Bundle failure=new Bundle(); failure.putString("stream", "HUKORI_PRIVACY_UI FAIL\n"+android.util.Log.getStackTraceString(error)); finish(Activity.RESULT_CANCELED,failure);
            });
        }
        if (variablesCheck && application.getPackageName().equals("com.hewei.hukori.dictionary.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getExternalFilesDir(null),"dictionary-startup-failure.txt").toPath(), android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                error.printStackTrace(System.err);
                Runtime.getRuntime().halt(2);
            });
        }
        if ((uiCorrectionCheck || uiCompletionPart!=null) && (application.getPackageName().equals("com.hewei.hukori.mishka.editorcheck") || (isCompletionEditor(application.getPackageName()) || application.getPackageName().equals("com.hewei.hukori.applicationsetshewei.editorcheck")) || application.getPackageName().equals("com.hewei.hukori.unification.editorcheck") || application.getPackageName().equals("com.hewei.hukori.uicorrection.editorcheck") || application.getPackageName().equals("com.hewei.hukori.disclosure.editorcheck") || application.getPackageName().equals("com.hewei.hukori.scenemotion.editorcheck"))) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "ui-correction-startup-failure.txt").toPath(), android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if (flowActionsCheck && application.getPackageName().equals("com.hewei.hukori.flow.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "flow-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Bundle result=new Bundle();result.putString("stream","HUKORI_FLOW UNCAUGHT\n"+android.util.Log.getStackTraceString(error));finish(Activity.RESULT_CANCELED,result);
            });
        }
        if (dialogCheck && (application.getPackageName().equals("com.hewei.hukori.dialog.editorcheck") || application.getPackageName().equals("com.hewei.hukori.runtimeui.editorcheck"))) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "dialog-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if(notificationCheck && application.getPackageName().equals("com.hewei.hukori.notificationlive.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "notification-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if((screenshotBridgeCheck && application.getPackageName().equals("com.hewei.hukori.screenshotreview.editorcheck")) ||
            (screenshotActionCheck && (application.getPackageName().equals("com.hewei.hukori.screenshotaction.editorcheck") || application.getPackageName().equals("com.hewei.hukori.screenshotoptions.editorcheck") || application.getPackageName().equals("com.hewei.hukori.protectedcapture.editorcheck")))) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "screenshot-action-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        if((inputActionsCheck || inputPipelineCheck) && (application.getPackageName().equals("com.hewei.hukori.inputactions.editorcheck") || application.getPackageName().equals("com.hewei.hukori.inputpipeline.editorcheck"))) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try {java.nio.file.Files.write(new java.io.File(application.getCacheDir(),"input-actions-uncaught.txt").toPath(),android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8));}catch(Throwable ignored){}

                Runtime.getRuntime().halt(2);
            });
        }
        if ((telephonyTriggerCheck || telephonySourcesOnly) && application.getPackageName().equals("com.hewei.hukori.telephony.editorcheck")) {
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->{
                try { java.nio.file.Files.write(new java.io.File(application.getCacheDir(), "telephony-uncaught.txt").toPath(), android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8)); } catch(Throwable ignored) {}
                Runtime.getRuntime().halt(2);
            });
        }
        super.callApplicationOnCreate(application);
    }
    private static void recordNetworkStartupFailure(android.app.Application application, Throwable error) {
        try {
            java.io.File file = java.io.File.createTempFile("hukori-network-application-startup-", ".txt", application.getCacheDir());
            java.nio.file.Files.write(file.toPath(), android.util.Log.getStackTraceString(error).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) { /* The instrumentation failure remains a failure. */ }
    }
    @Override public Activity newActivity(ClassLoader loader, String className, Intent intent)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        Activity activity=super.newActivity(loader,className,intent);
        if (variableShortcutUi && getTargetContext().getPackageName().equals(VariableShortcutUiChecks.PACKAGE)) {
            android.content.res.Configuration override = new android.content.res.Configuration();
            override.fontScale = intent.getFloatExtra("ownedVariableShortcutFontScale", 1f);
            activity.applyOverrideConfiguration(override);
        }
        if (applicationServicesUiCheck && getTargetContext().getPackageName().equals(ApplicationServiceUiChecks.PACKAGE)) {
            android.content.res.Configuration override = new android.content.res.Configuration();
            override.fontScale = intent.getFloatExtra("ownedApplicationServicesFontScale", 1f);
            activity.applyOverrideConfiguration(override);
        }
        if (nodeConfigurationCheck && NodeConfigurationUiChecks.isSystemStatePackage(getTargetContext().getPackageName())) {
            android.content.res.Configuration override = new android.content.res.Configuration();
            override.fontScale = intent.getFloatExtra("ownedNodeConfigurationFontScale", 1f);
            activity.applyOverrideConfiguration(override);
        }
        if (touchIdleUiCheck && getTargetContext().getPackageName().equals(TouchIdleUiChecks.PACKAGE)) {
            android.content.res.Configuration override=new android.content.res.Configuration();
            override.fontScale=intent.getFloatExtra("ownedTouchIdleFontScale",1f);
            activity.applyOverrideConfiguration(override);
        }
        if (sensorControlsUiCheck && getTargetContext().getPackageName().equals(SensorControlUiChecks.PACKAGE)) {
            android.content.res.Configuration override=new android.content.res.Configuration();
            override.fontScale=intent.getFloatExtra("ownedSensorFontScale",1f);
            activity.applyOverrideConfiguration(override);
        }
        if (systemControlsCheck && getTargetContext().getPackageName().equals(NotificationPanelUiChecks.PACKAGE)) {
            android.content.res.Configuration override = new android.content.res.Configuration();
            override.fontScale = intent.getFloatExtra("ownedNotificationPanelFontScale", 1f);
            activity.applyOverrideConfiguration(override);
        }
        if(systemBarsCheck && getTargetContext().getPackageName().equals(SystemBarUiChecks.PACKAGE)) {
            android.content.res.Configuration override=new android.content.res.Configuration();
            override.fontScale=intent.getFloatExtra("ownedSystemBarsFontScale",1f);
            activity.applyOverrideConfiguration(override);
        }
        if(keyTriggerCheck && getTargetContext().getPackageName().equals("com.hewei.hukori.keys.editorcheck")) {
            android.content.res.Configuration override=new android.content.res.Configuration();
            override.fontScale=intent.getFloatExtra("ownedKeysFontScale",1f);
            activity.applyOverrideConfiguration(override);
        }
        if(telephonyTriggerCheck && getTargetContext().getPackageName().equals("com.hewei.hukori.telephony.editorcheck")) {
            android.content.res.Configuration override=new android.content.res.Configuration();
            override.fontScale=intent.getFloatExtra("ownedTelephonyFontScale",1f);
            activity.applyOverrideConfiguration(override);
        }
        if(frozenSettingsCheck && getTargetContext().getPackageName().equals("com.hewei.hukori.frozencheck")) {
            android.content.res.Configuration override=new android.content.res.Configuration();
            override.fontScale=intent.getFloatExtra("ownedFrozenFontScale",1f);
            activity.applyOverrideConfiguration(override);
        }
        if(uiCompletionPart!=null && (PERFORMANCE_CURRENT.equals(getTargetContext().getPackageName()) || getTargetContext().getPackageName().equals("com.hewei.hukori.applicationsetshewei.editorcheck") || isCompletionEditor(getTargetContext().getPackageName()) || getTargetContext().getPackageName().equals("com.hewei.hukori.unification.editorcheck") || getTargetContext().getPackageName().equals("com.hewei.hukori.uicorrection.editorcheck") || getTargetContext().getPackageName().equals("com.hewei.hukori.disclosure.editorcheck") || (getTargetContext().getPackageName().equals("com.hewei.hukori.scenemotion.editorcheck") || (getTargetContext().getPackageName().equals("com.hewei.hukori.miuix.editorcheck") || getTargetContext().getPackageName().equals("com.hewei.hukori.miuixbeta03.editorcheck") || (getTargetContext().getPackageName().equals("com.hewei.hukori.miuixoverhaul.editorcheck") || getTargetContext().getPackageName().equals("com.hewei.hukori.miuixoverhaulhewei.editorcheck")))))) {
            android.content.res.Configuration override=new android.content.res.Configuration();
            override.fontScale=intent.getFloatExtra("ownedCompletionFontScale",1f);
            activity.applyOverrideConfiguration(override);
        }
        if (miuixImeCheck && (PERFORMANCE_CURRENT.equals(getTargetContext().getPackageName()) || getTargetContext().getPackageName().equals("com.hewei.hukori.miuix.editorcheck") || getTargetContext().getPackageName().equals("com.hewei.hukori.miuixbeta03.editorcheck") || (getTargetContext().getPackageName().equals("com.hewei.hukori.miuixoverhaul.editorcheck") || getTargetContext().getPackageName().equals("com.hewei.hukori.miuixoverhaulhewei.editorcheck")))) {
            android.content.res.Configuration override = new android.content.res.Configuration();
            override.fontScale = intent.getFloatExtra("ownedMiuixImeFontScale", 1f);
            activity.applyOverrideConfiguration(override);
        }
        if (capabilityBatchUiCheck && getTargetContext().getPackageName().equals(CapabilityBatchUiChecks.PACKAGE)) {
            android.content.res.Configuration override = new android.content.res.Configuration();
            override.fontScale = intent.getFloatExtra("ownedCapabilityBatchFontScale", 1f);
            activity.applyOverrideConfiguration(override);
        }
        if (executionDomainsCheck && getTargetContext().getPackageName().equals(HukoriDomainDeviceChecks.PACKAGE)) {
            android.content.res.Configuration override = new android.content.res.Configuration();
            override.fontScale = intent.getFloatExtra("ownedDomainsFontScale", 1f);
            activity.applyOverrideConfiguration(override);
        }
        return activity;
    }
    @Override public void callActivityOnCreate(Activity activity, Bundle state) {
        if ((capabilityBatchUiCheck || capabilityBatchOwnedCheck) && activity instanceof com.hewei.hukori.MainActivity
                && activity.getPackageName().equals(CapabilityBatchUiChecks.PACKAGE)) {
            // Only this owned test Activity appears above keyguard. Configure before
            // onCreate/resume. A functional chooser test separately requests normal system
            // dismissal only after proving the keyguard is unsecured; UI-only checks do not.
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 27) {
                activity.setShowWhenLocked(true);
                activity.setTurnScreenOn(true);
            }
        }
        if (systemControlsCheck && activity.getPackageName().equals(NotificationPanelUiChecks.PACKAGE)) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 27) { activity.setShowWhenLocked(true); activity.setTurnScreenOn(true); }
        }
        super.callActivityOnCreate(activity, state);
        if (networkEditorCheck && NetworkReleaseChecks.ownedPackage(activity.getPackageName())) {
            NetworkEditorChecks.onActivityCreated(activity);
        }
        if ((miuixMigrationCheck || miuixImeCheck || uiCompletionPart!=null || editorUiCheck || editorExitCheck) && (activity.getPackageName().equals("com.hewei.hukori.miuix.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.miuixbeta03.editorcheck") || (activity.getPackageName().equals("com.hewei.hukori.miuixoverhaul.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.miuixoverhaulhewei.editorcheck")))) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 27) { activity.setShowWhenLocked(true); activity.setTurnScreenOn(true); }
        }
        if (sensorControlsUiCheck && activity.getPackageName().equals(SensorControlUiChecks.PACKAGE)) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 27) { activity.setShowWhenLocked(true); activity.setTurnScreenOn(true); }
        }
        if((mishkaUiCheck || uiCorrectionCheck || uiCompletionPart!=null) && (activity.getPackageName().equals("com.hewei.hukori.mishka.editorcheck") || (isCompletionEditor(activity.getPackageName()) || activity.getPackageName().equals("com.hewei.hukori.applicationsetshewei.editorcheck")) || activity.getPackageName().equals("com.hewei.hukori.unification.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.uicorrection.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.disclosure.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.scenemotion.editorcheck"))) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if(Build.VERSION.SDK_INT>=27){activity.setShowWhenLocked(true);activity.setTurnScreenOn(true);}
        }
        if((inputPanelCheck || inputUiCheck || nodeConfigurationCheck || pickerUiCheck) && (activity.getPackageName().equals("com.hewei.hukori.keys.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.uiinput.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.uicorrection.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.disclosure.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.scenemotion.editorcheck"))) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if(Build.VERSION.SDK_INT>=27){activity.setShowWhenLocked(true);activity.setTurnScreenOn(true);}
        }
        if(dialogCheck && (activity.getPackageName().equals("com.hewei.hukori.dialog.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.runtimeui.editorcheck"))) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if(Build.VERSION.SDK_INT>=27){activity.setShowWhenLocked(true);activity.setTurnScreenOn(true);}
        }
        if(timeToastCheck && activity.getPackageName().equals("com.hewei.hukori.time.editorcheck")) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if(Build.VERSION.SDK_INT>=27){activity.setShowWhenLocked(true);activity.setTurnScreenOn(true);}
        }
        if (((continuousInteractionCheck || editorUiCheck || editorExitCheck) && activity.getPackageName().equals("com.hewei.hukori.immersiveui.editorcheck")) || (applicationTriggerCheck && activity.getPackageName().equals("com.hewei.hukori.appevents.editorcheck")) || (screenTriggerCheck && activity.getPackageName().equals("com.hewei.hukori.screen.editorcheck")) || (stateTriggerCheck && activity.getPackageName().equals("com.hewei.hukori.state.editorcheck")) || (deviceTriggerCheck && activity.getPackageName().equals("com.hewei.hukori.device.editorcheck"))) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 27) { activity.setShowWhenLocked(true); activity.setTurnScreenOn(true); }
        }
        if ((pickerUiCheck || motionCheck || editorUiCheck || editorExitCheck) && (activity.getPackageName().equals("com.hewei.hukori.motion.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.picker.editorcheck") || activity.getPackageName().equals(CapabilityPickerUiChecks.AVAILABILITY_PACKAGE))) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 27) { activity.setShowWhenLocked(true); activity.setTurnScreenOn(true); }
        }
        if (variablesCheck && (activity.getPackageName().equals("com.hewei.hukori.variables.editorcheck") || activity.getPackageName().equals("com.hewei.hukori.dictionary.editorcheck"))) {
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 27) { activity.setShowWhenLocked(true); activity.setTurnScreenOn(true); }
        }
        if (capabilityCheck && activity.getPackageName().equals("com.hewei.hukori.capabilitycheck")) {
            // Only the isolated review Activity may appear above keyguard. Never dismiss it.
            activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 27) {
                activity.setShowWhenLocked(true);
                activity.setTurnScreenOn(true);
            }
        }
    }
    /** Minimal protobuf wire adapter for read-only inspection of the minified release. */
    private static final class InspectWire {
        private final java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream();
        void varint(long value){while((value&~127L)!=0){output.write((int)(value&127)|128);value>>>=7;}output.write((int)value);}
        InspectWire number(int field,long value){varint(field*8L);varint(value);return this;}
        InspectWire text(int field,String text){byte[] value=text.getBytes(java.nio.charset.StandardCharsets.UTF_8);varint(field*8L+2);varint(value.length);output.write(value,0,value.length);return this;}
        byte[] bytes(){return output.toByteArray();}
        static long read(byte[] bytes,int[] offset){long result=0;for(int shift=0;shift<64;shift+=7){
            if(offset[0]>=bytes.length)throw new IllegalArgumentException("Truncated response");
            int next=bytes[offset[0]++]&255;result|=(long)(next&127)<<shift;if((next&128)==0)return result;
        }throw new IllegalArgumentException("Invalid varint");}
        static String text(byte[] bytes,int field){int[] offset={0};while(offset[0]<bytes.length){
            int tag=(int)read(bytes,offset);int wire=tag&7;
            if(wire==0)read(bytes,offset);
            else if(wire==2){long size=read(bytes,offset);if(size<0||size>bytes.length-offset[0])throw new IllegalArgumentException("Invalid response length");
                if(tag>>>3==field)return new String(bytes,offset[0],(int)size,java.nio.charset.StandardCharsets.UTF_8);offset[0]+=(int)size;}
            else if(wire==1||wire==5){int size=wire==1?8:4;if(size>bytes.length-offset[0])throw new IllegalArgumentException("Truncated field");offset[0]+=size;}
            else throw new IllegalArgumentException("Unsupported wire type");
        }return "";}
    }
    private void finishApplicationTriggerFailure(Throwable error) {
        String trace=android.util.Log.getStackTraceString(error);
        try {java.io.File directory=getTargetContext().getExternalFilesDir(null);
            java.nio.file.Files.write(new java.io.File(directory,"application-trigger-startup-failure.txt").toPath(),trace.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }catch(Throwable ignored){}
        Bundle result=new Bundle();result.putString("stream","HUKORI_APPLICATION_TRIGGER_UI startup_failed=1\n"+trace);
        finish(Activity.RESULT_CANCELED,result);
    }
    @Override public void onStart() {
        if (miuixPerformanceCheck) { MiuixPerformanceCheck.run(this, miuixPerformanceAdjacent, miuixPerformanceDiagnostics); return; }
        if (isPerformancePackage(getTargetContext().getPackageName())) {
            boolean currentUi = PERFORMANCE_CURRENT.equals(getTargetContext().getPackageName());
            if (currentUi && miuixImeCheck) {
                MiuixImeChecks.run(this, miuixImeLandscape);
            } else if (currentUi && miuixMigrationCheck) {
                MiuixMigrationChecks.run(this);
            } else if (currentUi && uiCompletionPart != null) {
                UiCompletionChecks.run(this, uiCompletionPart);
            } else {
                Bundle result = new Bundle();
                result.putString("stream", "Select an owned Miuix performance or UI fixture");
                finish(Activity.RESULT_CANCELED, result);
            }
            return;
        }
        if (applicationDirectorySystemArgs != null) {
            ApplicationDirectoryFailures.install(this);
            try { ApplicationDirectorySystemChecks.run(this, applicationDirectorySystemArgs); }
            catch (Throwable error) { ApplicationDirectoryFailures.finish(this, error); }
            return;
        }
        if (capabilityTextSystemArgs != null) { CapabilityTextSystemChecks.run(this, capabilityTextSystemArgs); return; }
        if (getTargetContext().getPackageName().equals("com.hewei.hukori.applicationsetshewei.editorcheck") && !applicationSetsCheck && applicationSetsRecovery == null && uiCompletionPart == null) {
            Bundle result = new Bundle(); result.putString("stream", "HUKORI_APPLICATION_SETS refused: explicit owned fixture required");
            finish(Activity.RESULT_CANCELED, result); return;
        }
        if (shortcutContracts) { ShortcutContractChecks.run(this); return; }
        if (variableNfcContracts) { VariableNfcContractChecks.run(this); return; }
        if (variableShortcutUi) { VariableShortcutUiChecks.run(this); return; }
        if (applicationDomainSystemArgs != null) { ApplicationExecutionSystemChecks.run(this, applicationDomainSystemArgs); return; }
        if (networkCheck || networkStorageCheck || networkReleaseCheck || networkBackgroundCheck || networkRecoveryCheck || networkProviderCheck || networkTlsCheck || networkEditorCheck) {
            try { if (networkProviderCheck) NetworkReleaseChecks.runProvider(this, networkProviderArgs); else if (networkTlsCheck) NetworkReleaseChecks.runTls(this, networkTlsArgs); else if (networkRecoveryCheck) NetworkReleaseChecks.runRecovery(this); else if (networkBackgroundCheck) NetworkReleaseChecks.runBackground(this); else if (networkReleaseCheck) NetworkReleaseChecks.run(this); else if (networkEditorCheck) NetworkEditorChecks.run(this, networkEditorPart); else if (networkStorageCheck) NetworkStorageChecks.run(this); else NetworkDeviceChecks.run(this, networkPhysicalArgs); }
            catch (Throwable error) {
                String trace = android.util.Log.getStackTraceString(error);
                try {
                    java.io.File file = new java.io.File(getTargetContext().getCacheDir(),
                            "hukori-network-startup-failure-" + java.util.UUID.randomUUID() + ".txt");
                    java.nio.file.Files.write(file.toPath(), trace.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (Throwable ignored) { /* Preserve the failure in instrumentation output. */ }
                Bundle result = new Bundle();
                result.putString("stream", "HUKORI_NETWORK startup_or_export_failed=1\n" + trace);
                finish(Activity.RESULT_CANCELED, result);
            }
            return;
        }
        if ((getTargetContext().getPackageName().equals("com.hewei.hukori.miuix.editorcheck") || getTargetContext().getPackageName().equals("com.hewei.hukori.miuixbeta03.editorcheck") || (getTargetContext().getPackageName().equals("com.hewei.hukori.miuixoverhaul.editorcheck") || getTargetContext().getPackageName().equals("com.hewei.hukori.miuixoverhaulhewei.editorcheck"))) &&
                !miuixMigrationCheck && !miuixImeCheck && uiCompletionPart == null && !editorUiCheck && !editorExitCheck) {
            Bundle result = new Bundle();
            result.putString("stream", "HUKORI_MIUIX refused: an explicit UI fixture is required");
            finish(Activity.RESULT_CANCELED, result); return;
        }
        if (miuixImeCheck) { MiuixImeChecks.run(this, miuixImeLandscape); return; }
        if (miuixMigrationCheck) { MiuixMigrationChecks.run(this); return; }
        if (touchIdleUiCheck) { TouchIdleUiChecks.run(this); return; }
        if (capabilityBatchOwnedCheck) { CapabilityBatchOwnedChecks.run(this, capabilityBatchOwnedStage); return; }
        if (capabilityBatchUiCheck) { CapabilityBatchUiChecks.run(this, capabilityBatchUiStage); return; }
        if (deviceInteractionsUiCheck) { DeviceInteractionUiChecks.run(this); return; }
        if (applicationActionsUiCheck) { ApplicationActionUiChecks.run(this); return; }
        if (executionDomainsCheck) { HukoriDomainDeviceChecks.run(this, executionDomainsEditorOnly); return; }
        if (applicationServicesUiCheck) { ApplicationServiceUiChecks.run(this, applicationServicesUiPhase); return; }
        if (sensorControlsUiCheck) { SensorControlUiChecks.run(this); return; }
        if(systemBarsCheck){SystemBarUiChecks.run(this);return;}
        if(systemControlsCheck){SystemControlsChecks.run(this);return;}
        if(actionConditionAuditCheck){ActionConditionAuditChecks.run(this);return;}
        if(connectivityBenchmarkCheck){ConnectivityDeviceBenchmark.run(this);return;}
        if(connectivityCheck){ConnectivityUiChecks.run(this);return;}
        if(flowActionsCheck){FlowDeviceChecks.run(this, flowEditorOnly);return;}
        if(screenshotBridgeCheck) {
            if(!getTargetContext().getPackageName().equals("com.hewei.hukori.screenshotreview.editorcheck"))
                throw new IllegalStateException("Screenshot broker verification requires its owned test package");
            org.json.JSONObject result=new org.json.JSONObject();
            try { ScreenshotBridgeChecks.INSTANCE.run(getTargetContext());result.put("success",true); }
            catch(Throwable error) { try { result.put("success",false).put("error",android.util.Log.getStackTraceString(error)); } catch(org.json.JSONException ignored) {} }
            try {
                java.io.File file=new java.io.File(getTargetContext().getExternalFilesDir(null),"screenshot-review-"+System.currentTimeMillis()+".json");
                java.nio.file.Files.write(file.toPath(),result.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch(Throwable error) { try { result.put("evidenceWriteError",error.toString()); } catch(org.json.JSONException ignored) {} }
            Bundle reply=new Bundle();reply.putString("stream",result.toString());
            finish(result.optBoolean("success") ? Activity.RESULT_OK : Activity.RESULT_CANCELED,reply);return;
        }
        if(screenshotActionCheck){ScreenshotActionDeviceChecks.run(this,screenshotOptionsUiOnly);return;}
        if(inputPipelineCheck){InputPipelineDeviceChecks.run(this,inputGestureTimingCheck);return;}
        if(inputActionsCheck){InputActionDeviceChecks.run(this);return;}
        if(screenConnectionCheck){ScreenContentDeviceChecks.connectionOnly(this);return;}
        if(screenContentCheck){ScreenContentDeviceChecks.run(this);return;}
        if(privacyUsageCheck){PrivacyUsageUiChecks.run(this);return;}
        if(inputPanelCheck){InputPanelUiChecks.run(this);return;}
        if(notificationCheck){NotificationDeviceChecks.run(this);return;}
        if(dialogCheck){DialogDeviceChecks.run(this,runtimeWindowsOnly,runtimeUiLockedFixture);return;}
        if(inputUiCheck){InputUiChecks.run(this);return;}
        if (applicationSetsRecovery != null) { ApplicationSetRecoveryChecks.run(this, applicationSetsRecovery, applicationSetsRecoveryToken); return; }
        if(applicationSetsCheck){ApplicationSetDeviceChecks.run(this);return;}
        if(uiCompletionPart!=null){UiCompletionChecks.run(this,uiCompletionPart);return;}
        if(uiCorrectionCheck){UiCorrectionChecks.run(this);return;}
        if(mishkaUiCheck){MishkaUiChecks.run(this,mishkaQuick);return;}
        if(timeToastCheck){TimeToastUiChecks.run(this);return;}
        if(variablesCheck){VariableDeviceChecks.run(this);return;}
        if(sqlDatabaseCheck){SqlUiChecks.run(this);return;}
        if(nodeConfigurationCheck){NodeConfigurationUiChecks.run(this);return;}
        if(applicationTriggerCheck){
            if(!getTargetContext().getPackageName().equals("com.hewei.hukori.appevents.editorcheck"))throw new IllegalStateException("Isolated application trigger fixture required");
            Thread.setDefaultUncaughtExceptionHandler((thread,error)->finishApplicationTriggerFailure(error));
            try {ApplicationTriggerUiChecks.run(this);} catch(Throwable error){finishApplicationTriggerFailure(error);}
            return;
        }
        if(continuousInteractionCheck){ContinuousInteractionChecks.run(this);return;}
        if(settingsScriptArgs!=null){SettingsScriptChecks.run(this,settingsScriptArgs);return;}
        if(telephonySourcesOnly){TelephonySourceDeviceChecks.runOnly(this);return;}
        if(telephonyTriggerCheck){TelephonyTriggerUiChecks.run(this);return;}
        if(keyTriggerCheck){KeyTriggerUiChecks.run(this);return;}
        if(screenshotTriggerCheck){ScreenshotTriggerUiChecks.run(this);return;}
        if(screenTriggerCheck){ScreenTriggerUiChecks.run(this);return;}
        if(deviceTriggerCheck){DeviceTriggerUiChecks.run(this);return;}
        if(stateTriggerCheck){StateTriggerUiChecks.run(this);return;}
        if(pickerUiCheck){CapabilityPickerUiChecks.run(this);return;}
        if(motionCheck){MotionDeviceChecks.run(this,motionPart);return;}
        if(deviceCapabilitiesCheck){DeviceCapabilityUiChecks.run(this);return;}
        if(capabilityCheck){CapabilityDeviceChecks.run(this);return;}
        if(workbenchCheck){CommandWorkbenchDeviceChecks.run(this);return;}
        if(externalTriggerCheck){if(externalTriggerUiOnly)ExternalTriggerDeviceChecks.runUiOnly(this);else ExternalTriggerDeviceChecks.run(this);return;}
        if(editSessionCheck){EditSessionDeviceChecks.run(this);return;}
        if(frozenSettingsCheck){FrozenSettingsDeviceChecks.run(this);return;}
        if(reloadCheck){ReloadDeviceChecks.run(this);return;}
        if(editorExitCheck){EditorUiChecks.run(this,true);return;}
        if(editorUiCheck){EditorUiChecks.run(this,false);return;}
        if(editorCheck){EditorDeviceChecks.run(this,editorProfile);return;}
        if(predictiveBackCheck){PredictiveBackDeviceChecks.run(this);return;}
        if(benchmarkArgs!=null){LibraryUiBenchmark.run(this,benchmarkArgs);return;}
        if(hookUiCheck){HookUiChecks.run(this);return;}
        if(backendInspect){
            Bundle result=new Bundle();
            try {Bundle reply=null;long deadline=SystemClock.elapsedRealtime()+35000;
                while(SystemClock.elapsedRealtime()<deadline){reply=getTargetContext().getContentResolver().call(android.net.Uri.parse("content://com.hewei.hukori.bridge"),"connectRuntime",null,null);if(reply!=null&&reply.getBinder("runtimeBinder")!=null)break;Thread.sleep(500);}
                IBinder binder=reply==null?null:reply.getBinder("runtimeBinder");
                result.putString("runtime",binder==null?"unavailable":com.hewei.hukori.ipc.IHukoriRuntime.Stub.asInterface(binder).getState());
                result.putBoolean("store",reply!=null&&reply.getBinder("storeBinder")!=null);
                if(binder!=null)result.putInt("runtimeProtocol",com.hewei.hukori.ipc.IHukoriRuntime.Stub.asInterface(binder).getProtocolVersion());
                if(reply!=null&&reply.getBinder("storeBinder")!=null) {
                    // Read builtin metadata only. Never publish rules, execute actions or reload the module.
                    com.hewei.hukori.ipc.IHukoriStore store=com.hewei.hukori.ipc.IHukoriStore.Stub.asInterface(reply.getBinder("storeBinder"));
                    JSONArray providers=new JSONArray();String cursor="";Set<String> seen=new HashSet<>();
                    do {
                        if(!seen.add(cursor))throw new IllegalStateException("Repeated catalog cursor");
                        JSONObject query=new JSONObject().put("origin","BUILTIN").put("limit",100).put("cursor",cursor);
                        // Use the documented wire fields: R8 may inline generated protobuf builders
                        // out of the installed APK even when the test APK applies its name mapping.
                        byte[] request=new InspectWire().number(1,com.hewei.hukori.ipc.StoreEndpoint.VERSION)
                            .text(2,"capabilities").number(3,android.os.Process.myUid()/100000).text(9,query.toString()).bytes();
                        byte[] response=store.request(request);
                        String error=InspectWire.text(response,2);
                        if(!error.isEmpty())throw new IllegalStateException(error);
                        JSONObject page=new JSONObject(InspectWire.text(response,7));JSONArray items=page.optJSONArray("items");
                        if(items!=null)for(int i=0;i<items.length();i++)providers.put(items.getJSONObject(i).optString("provider"));
                        cursor=page.optString("next");
                    }while(!cursor.isEmpty());
                    result.putString("backendBuiltinProviders",providers.toString());
                }
                finish(Activity.RESULT_OK,result);
            }catch(Throwable e){result.putString("error",android.util.Log.getStackTraceString(e));finish(Activity.RESULT_CANCELED,result);}return;
        }
        if(systemCheck){try{SystemBackendChecks.run(this);}catch(Throwable e){Bundle result=new Bundle();result.putString("stack",android.util.Log.getStackTraceString(e));finish(Activity.RESULT_CANCELED,result);}return;}
        if(libraryCheck) {
            if((getTargetContext().getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)==0) {
                Bundle result=new Bundle();result.putString("stream","HUKORI_LIBRARY requires signed debug instrumentation; release uses public-boundary runtime and UI tests");
                finish(Activity.RESULT_CANCELED,result);return;
            }
            LibraryDeviceChecks.run(this);return;
        }
        if(uiReview) { new UiReviewInstrumentation().review(this); return; }
        try {
            sessionClass = getTargetContext().getClassLoader().loadClass("com.hewei.hukori.runtime.RuntimeSession");
            session = sessionClass.getConstructor(Object.class).newInstance(getTargetContext());
            test("three_language_chain", this::chain);
            test("android_java_interop", this::interop);
            test("condition_contracts", this::conditions);
            test("shell_streams_and_exit", this::shell);
            test("cancellation_and_deadline", this::cancelAndTimeout);
            test("dexkit_owned_target_and_cache", this::dexkit);
            test("java_adapter_and_external_dex", this::adapters);
            test("shortx_bridge_and_injected_variables", this::bridge);
            test("shared_shell_environment", this::sharedShell);
            test("default_io_ui_dispatchers", this::dispatchers);
            test("app_shell_proxy_binder", this::shellProxy);
        } catch (Throwable error) { failure("startup", error); }
        finally {
            if (session != null) try { sessionClass.getMethod("close").invoke(session); } catch (Throwable error) { failure("cleanup", error); }
            Bundle result = new Bundle(); result.putString("stream", "\nHUKORI_TESTS passed=" + passed + " failed=" + failed + "\n");
            result.putInt("passed", passed); result.putInt("failed", failed);
            finish(failed == 0 ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
        }
    }
    private void test(String name, Checked body) {
        try { body.run(); passed++; Bundle b = new Bundle(); b.putString("test", name); b.putString("result", "PASS"); sendStatus(0, b); }
        catch (Throwable error) { failure(name, error); }
    }
    private void failure(String name, Throwable error) {
        failed++; if (error instanceof InvocationTargetException && error.getCause() != null) error = error.getCause();
        Bundle b = new Bundle(); b.putString("test", name); b.putString("result", "FAIL"); b.putString("stack", android.util.Log.getStackTraceString(error)); sendStatus(-2, b);
    }
    private static void eq(Object expected, Object actual) { if (!Objects.equals(expected, actual)) throw new AssertionError("expected=" + expected + " actual=" + actual); }
    private static JSONObject node(String language, String source) throws Exception {
        return new JSONObject().put("id", UUID.randomUUID().toString()).put("language", language).put("source", source).put("timeoutMs", 5000);
    }
    private static JSONObject rule(JSONArray conditions, JSONArray actions) throws Exception {
        return new JSONObject().put("id", UUID.randomUUID().toString()).put("name", "Release 验收").put("hook", JSONObject.NULL).put("conditions", conditions).put("actions", actions);
    }
    private String submit(JSONObject rule) throws Exception { return (String)sessionClass.getMethod("execute", String.class).invoke(session, rule.toString()); }
    private JSONObject await(String id) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 12000;
        while (SystemClock.elapsedRealtime() < deadline) {
            JSONArray all = new JSONArray((String)sessionClass.getMethod("recordsJson").invoke(session));
            for (int i = 0; i < all.length(); i++) { JSONObject r = all.getJSONObject(i); if (id.equals(r.getString("id")) && !"RUNNING".equals(r.getString("status"))) return r; }
            Thread.sleep(20);
        }
        throw new AssertionError("No terminal result within 12s");
    }
    private JSONObject run(String language, String source) throws Exception { return await(submit(rule(new JSONArray(), new JSONArray().put(node(language, source))))); }
    private static String output(JSONObject record, int index, String key) throws Exception { return record.getJSONArray("steps").getJSONObject(index).getJSONObject("output").getString(key); }
    private void chain() throws Exception {
        JSONObject r = await(submit(rule(new JSONArray().put(node("JS", "true;")), new JSONArray()
            .put(node("JS", "var sampleValue = 1 + 2; sampleValue;"))
            .put(node("MVEL", "Integer.parseInt(jsRet) + 1"))
            .put(node("SHELL", "printf 'hukori-ok'")))));
        Bundle b = new Bundle(); b.putString("hukori_record", r.toString()); sendStatus(0, b);
        eq("SUCCESS", r.getString("status")); eq("3", output(r, 1, "jsRet")); eq("4", output(r, 2, "mvelRet")); eq("hukori-ok", output(r, 3, "shellOut")); eq("0", output(r, 3, "shellCode"));
    }
    private void interop() throws Exception {
        JSONObject r = run("JS", "importClass(java.lang.Integer); console.log('hello'); Integer.parseInt('6');");
        eq("SUCCESS", r.getString("status")); eq("6", output(r, 0, "jsRet")); eq("hello", r.getJSONArray("logs").getString(0));
        eq("true", output(run("JS", "Packages.android.os.Build.VERSION.SDK_INT >= 26;"), 0, "jsRet"));
        eq("true", output(run("JS", "hook.result === true"), 0, "jsRet"));
        eq("{\"answer\":3}", output(run("JS", "JSON.stringify({answer: 3});"), 0, "jsRet"));
        run("JS", "var privateValue = 2;"); eq("undefined", output(run("JS", "typeof privateValue;"), 0, "jsRet"));
        eq(getTargetContext().getPackageName(), output(run("MVEL", "context.getPackageName()"), 0, "mvelRet"));
    }
    private void conditions() throws Exception {
        JSONObject r = await(submit(rule(new JSONArray().put(node("JS", "1")), new JSONArray().put(node("JS", "3")))));
        eq("NOT_MATCHED", r.getString("status")); eq(1, r.getJSONArray("steps").length());
        r = await(submit(rule(new JSONArray().put(node("MVEL", "'true'")), new JSONArray()))); eq("FAILED", r.getString("status"));
        r = await(submit(rule(new JSONArray().put(node("MVEL", "true")), new JSONArray()))); eq("SUCCESS", r.getString("status"));
        r = await(submit(rule(new JSONArray().put(node("SHELL", "exit 7")), new JSONArray()))); eq("NOT_MATCHED", r.getString("status"));
    }
    private void shell() throws Exception {
        JSONObject r = run("SHELL", "printf out; printf err >&2; exit 7"); eq("SUCCESS", r.getString("status"));
        eq("out", output(r, 0, "shellOut")); eq("err", output(r, 0, "shellErr")); eq("7", output(r, 0, "shellCode"));
    }
    private void cancelAndTimeout() throws Exception {
        JSONObject timed = rule(new JSONArray(), new JSONArray().put(node("JS", "while(true) {}").put("timeoutMs", 150)));
        eq("TIMED_OUT", await(submit(timed)).getString("status"));
        JSONObject slow = rule(new JSONArray(), new JSONArray().put(node("JS", "java.lang.Thread.sleep(500); 3")));
        String id = submit(slow); sessionClass.getMethod("cancel", String.class).invoke(session, id); eq("CANCELLED", await(id).getString("status"));
    }
    private void adapters() throws Exception {
        JSONObject r=run("JS", "var count = 0; var task = new JavaAdapter(java.lang.Runnable, { run: function() { count = 9; } }); task.run(); count;");
        eq("SUCCESS",r.getString("status")); eq("9",output(r,0,"jsRet"));
        r=run("JS", "var th = new java.lang.Thread(function() { console.log('thread-ok'); }); th.start(); th.join(); 'joined';");
        eq("SUCCESS",r.getString("status"));eq("joined",output(r,0,"jsRet"));
        String target=getTargetContext().getPackageManager().getApplicationInfo("com.hewei.hukori.target",0).sourceDir;
        String code="var loader = new Packages.dalvik.system.PathClassLoader("+JSONObject.quote(target)+", context.getClassLoader()); loader.loadClass('com.hewei.hukori.target.TargetActivity').getName();";
        eq("com.hewei.hukori.target.TargetActivity",output(run("JS",code),0,"jsRet"));
    }
    private void bridge() throws Exception {
        JSONObject globals = new JSONObject().put("counter",new JSONObject().put("scalar","7"));
        JSONObject command = rule(new JSONArray(),new JSONArray().put(node("JS","3"))).put("name","Bridge target");
        sessionClass.getMethod("configure",String.class).invoke(session,new JSONObject().put("schemaVersion",2).put("globals",globals).put("rules",new JSONArray().put(command)).toString());
        JSONObject r=run("JS", "shortx.writeGlobalVar('answer','4'); shortx.readGlobalVar('answer') + ':' + shortx.queryDAIdByTitle('Bridge').size();");
        eq("SUCCESS",r.getString("status"));eq("4:1",output(r,0,"jsRet"));
        JSONObject vars=rule(new JSONArray(),new JSONArray().put(node("JS","globalVarOf$counter + localVarOf$item + argOf$name")))
            .put("locals",new JSONObject().put("item",new JSONObject().put("scalar","x"))).put("parameters",new JSONObject().put("name","y"));
        eq("7xy",output(await(submit(vars)),0,"jsRet"));
    }
    private void sharedShell() throws Exception {
        eq("SUCCESS",run("SHELL","export HUKORI_TEST_VALUE=kept; cd /data/local/tmp").getString("status"));
        eq("kept:/data/local/tmp",output(run("SHELL","printf '%s:%s' \"$HUKORI_TEST_VALUE\" \"$PWD\""),0,"shellOut"));
    }
    private void dispatchers() throws Exception {
        for(String mode : new String[]{"Default","IO","UI"}) {
            JSONObject action = node("JS","java.lang.Thread.currentThread().getName() + ':' + (Packages.android.os.Looper.myLooper() != null)").put("thread",mode);
            JSONObject result=await(submit(rule(new JSONArray(),new JSONArray().put(action))));
            eq("SUCCESS", result.getString("status"));
            String value=output(result,0,"jsRet");
            if(mode.equals("UI")) eq("HukoriJS:true",value);
            else if(!value.startsWith("DefaultDispatcher-worker-")) throw new AssertionError("Unexpected dispatcher: "+value);
            eq(android.os.Process.myUid(), result.getInt("uid"));
            eq(getTargetContext().getPackageName(), result.getString("actualProcess"));
        }
    }
    private void shellProxy() throws Exception {
        CountDownLatch connected=new CountDownLatch(1);IBinder[] service=new IBinder[1];
        ServiceConnection connection=new ServiceConnection() {
            public void onServiceConnected(ComponentName name,IBinder binder){service[0]=binder;connected.countDown();}
            public void onServiceDisconnected(ComponentName name){service[0]=null;}
        };
        Intent intent=new Intent().setClassName(getTargetContext(),"com.hewei.hukori.data.AppShellService");
        if(!getTargetContext().bindService(intent,connection,Context.BIND_AUTO_CREATE))throw new AssertionError("Shell proxy bind failed");
        try {
            if(!connected.await(10,TimeUnit.SECONDS))throw new AssertionError("Shell proxy timeout");
            JSONObject first=awaitShell(service[0],startShell(service[0],"export HUKORI_PROXY_TEST=kept; printf out; printf err >&2; false",false));
            eq(getTargetContext().getPackageName(),first.getString("launchProcess"));eq(android.os.Process.myUid(),first.getInt("launchUid"));eq(1,first.getInt("code"));eq("out",first.getString("out"));eq("err",first.getString("err"));
            JSONObject second=awaitShell(service[0],startShell(service[0],"printf '%s' \"$HUKORI_PROXY_TEST\"",false));
            eq("kept",second.getString("out"));
            JSONObject single=awaitShell(service[0],startShell(service[0],"printf '%s' \"${HUKORI_PROXY_TEST:-fresh}\"",true));
            eq("fresh",single.getString("out"));
        } finally {getTargetContext().unbindService(connection);}
    }
    private String startShell(IBinder binder,String source,boolean single) throws Exception {
        Parcel request=Parcel.obtain(),reply=Parcel.obtain();
        try {
            request.writeInterfaceToken("com.hewei.hukori.ipc.IHukoriShell");request.writeString(source);request.writeString("/system/bin/sh");request.writeInt(single?1:0);request.writeLong(5000);
            if(!binder.transact(IBinder.FIRST_CALL_TRANSACTION,request,reply,0))throw new AssertionError("Shell start transaction failed");
            reply.readException();return reply.readString();
        } finally {request.recycle();reply.recycle();}
    }
    private JSONObject awaitShell(IBinder binder,String id) throws Exception {
        long deadline=SystemClock.elapsedRealtime()+7000;
        while(SystemClock.elapsedRealtime()<deadline) {
            Parcel request=Parcel.obtain(),reply=Parcel.obtain();
            try {
                request.writeInterfaceToken("com.hewei.hukori.ipc.IHukoriShell");request.writeString(id);
                if(!binder.transact(IBinder.FIRST_CALL_TRANSACTION+1,request,reply,0))throw new AssertionError("Shell poll transaction failed");
                reply.readException();JSONObject result=new JSONObject(reply.readString());
                if(result.getBoolean("done")){if(!result.isNull("error"))throw new AssertionError(result.getString("error"));return result;}
            } finally {request.recycle();reply.recycle();}
            Thread.sleep(20);
        }
        throw new AssertionError("Shell proxy did not finish");
    }
    private void dexkit() throws Exception {
        CountDownLatch connected = new CountDownLatch(1); IBinder[] service = new IBinder[1];
        ServiceConnection connection = new ServiceConnection() {
            public void onServiceConnected(ComponentName name, IBinder binder) { service[0] = binder; connected.countDown(); }
            public void onServiceDisconnected(ComponentName name) { service[0] = null; }
        };
        // The service's manifest identity remains stable in the release APK.
        Intent intent = new Intent().setClassName(getTargetContext(), "com.hewei.hukori.discovery.DiscoveryService");
        if (!getTargetContext().bindService(intent, connection, Context.BIND_AUTO_CREATE)) throw new AssertionError("Discovery bind failed");
        try {
            if (!connected.await(10, TimeUnit.SECONDS)) throw new AssertionError("Discovery connection timed out");
            String spec = new JSONObject().put("packageName", "com.hewei.hukori.target").put("processName", "com.hewei.hukori.target").put("matchString", "hukori.dexkit.sample.v1").toString();
            String first = resolve(service[0], spec); JSONObject result = new JSONObject(first);
            eq("com.hewei.hukori.target.TargetActivity", result.getString("className")); eq("calculate", result.getString("methodName"));
            eq("int", result.getJSONArray("parameterTypes").getString(0)); eq(first, resolve(service[0], spec));
        } finally { getTargetContext().unbindService(connection); }
    }
    private String resolve(IBinder binder, String spec) throws Exception {
        Parcel request = Parcel.obtain(), response = Parcel.obtain();
        try { request.writeInterfaceToken("com.hewei.hukori.discovery.IDiscovery"); request.writeString(spec);
            if (!binder.transact(IBinder.FIRST_CALL_TRANSACTION, request, response, 0)) throw new AssertionError("Unknown discovery transaction");
            response.readException(); return response.readString();
        } finally { request.recycle(); response.recycle(); }
    }
}
