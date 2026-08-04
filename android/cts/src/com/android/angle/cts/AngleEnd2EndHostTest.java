/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.angle.cts;

import static org.junit.Assert.assertFalse;

import com.android.compatibility.common.util.PropertyUtil;
import com.android.tradefed.config.Option;
import com.android.tradefed.device.DeviceNotAvailableException;
import com.android.tradefed.device.ITestDevice;
import com.android.tradefed.log.LogUtil.CLog;
import com.android.tradefed.metrics.proto.MetricMeasurement.Metric;
import com.android.tradefed.result.FailureDescription;
import com.android.tradefed.result.FileInputStreamSource;
import com.android.tradefed.result.ITestInvocationListener;
import com.android.tradefed.result.LogDataType;
import com.android.tradefed.result.TestDescription;
import com.android.tradefed.result.error.TestErrorIdentifier;
import com.android.tradefed.result.skipped.SkipReason;
import com.android.tradefed.testtype.IDeviceTest;
import com.android.tradefed.testtype.IRemoteTest;
import com.android.tradefed.testtype.ITestCollector;
import com.android.tradefed.testtype.ITestFilterReceiver;
import com.android.tradefed.testtype.junit4.BaseHostJUnit4Test;
import com.android.tradefed.testtype.junit4.DeviceTestRunOptions;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public class AngleEnd2EndHostTest extends BaseHostJUnit4Test
        implements IDeviceTest, IRemoteTest, ITestCollector, ITestFilterReceiver {

    private static final String TAG = "AngleEnd2EndHostTest";

    private static final String OUTPUT_DIRECTORY = "/sdcard";
    private static final String STDOUT_FILE_NAME = "out.txt";
    private static final String RESULTS_FILE_NAME = "output.json";

    // Vendors are required to set ro.board.first_api_level property to 202604 to comply with the
    // requirement of launching new devices in Android 17. ANGLE end-to-end CTS is required on
    // new Android 17 devices and onward, even if ANGLE is not set as the system GL driver. This
    // test uses ro.vendor.api_level (equivalent to ro.board.first_api_level) to exclude devices
    // upgrading to Android 17 or later.
    private static final Integer MINIMUM_VENDOR_API_LEVEL = 202604;
    private static final String ANGLE_E2E_TEST_PKG_NAME = "com.android.angle.test";
    private static final String ANGLE_DRIVER_NAME = "angle";
    private static final String SETTINGS_GLOBAL_DRIVER_PKGS = "angle_gl_driver_selection_pkgs";
    private static final String SETTINGS_GLOBAL_DRIVER_VALUES = "angle_gl_driver_selection_values";
    private static final String FEATURE_PC = "android.hardware.type.pc";

    ITestDevice mDevice;
    private long mStartTime;

    @Option(
            name = "gtest_filter",
            description =
                    "Gtest filter. ':' separator to include next. ':-' separator to exclude next."
                            + " '*' match any string. '?' match any single character. ''")
    private String mGtestFilter = "";

    @Option(name = "skip-api-level-check", description = "Skip API level check. Default is false.")
    private boolean mSkipApiLevelCheck = false;

    static final int DEFAULT_MAX_TIMEOUT_MINUTES = 240;

    @Option(
            name = "cts-module-timeout-minutes",
            description =
                    "Timeout for the entire CTS module in minutes. Default is 60. Max is "
                            + DEFAULT_MAX_TIMEOUT_MINUTES
                            + " minutes.")
    private int mCtsModuleTimeoutMinutes = 60;

    @Option(
            name = "allow-unbounded-timeouts",
            description =
                    "Bypass the safety cap ("
                            + DEFAULT_MAX_TIMEOUT_MINUTES
                            + " minutes) for CTS module timeouts. Use with caution for"
                            + " slow hardware.")
    private boolean mAllowUnboundedTimeouts = false;

    @Option(
            name = "override-expectations-file",
            description =
                    "An absolute path on the device to an expectation file to override the default"
                            + " expectations. Example: --override-expectations-file"
                            + " /sdcard/my_override.txt. If empty, no override is performed.")
    private String mOverrideExpectationsFile = "";

    private boolean mCollectTestsOnly = false;
    private HashSet<String> mIncludeFilters = new HashSet<>();
    private HashSet<String> mExcludeFilters = new HashSet<>();
    private String mAngleGlDriverSelectionPkgs = null;
    private String mAngleGlDriverSelectionValues = null;

    /** {@inheritDoc} */
    @Override
    public void setDevice(ITestDevice device) {
        mDevice = device;
    }

    /** {@inheritDoc} */
    @Override
    public void setCollectTestsOnly(boolean shouldCollectTest) {
        mCollectTestsOnly = shouldCollectTest;
    }

    static String getGlobalSetting(ITestDevice device, String globalSetting) throws Exception {
        device.waitForDeviceAvailable();
        String ret = device.getSetting("global", globalSetting);
        if (ret.equals("null")) {
            return "\"\"";
        }
        return ret;
    }

    static void setGlobalSetting(ITestDevice device, String globalSetting, String value)
            throws Exception {
        device.waitForDeviceAvailable();
        device.setSetting("global", globalSetting, value);
        device.executeShellCommand("am refresh-settings-cache");
    }

    TestDescription createTestDescription(String testName) {
        // Example input:
        // CTS host Java pkg/class name:   com.android.angle.cts.AngleEnd2EndHostTest
        // GoogleTest C++ class/test name: BasicUniformUsageTest.Integer/ES2_Vulkan
        //                                 |     Left part     | |   Right part   |
        //                                                      ^ Search for the 1st period.
        //
        // This function massages above input strings by locating the 1st period in the GoogleTest
        // (ANGLE E2E) class/test name, then appends the left part to the CTS Java pkg/class name w/
        // '.' in between, and reports it to TestDescription as the class name. And then reports the
        // right part as the test name to TestDescription. The TestDescription stringifies class and
        // test names by inserting a '#' in between. See below.
        //
        // Example output of TestDescription:
        // |                     Class name                               | |   Test name    |
        // com.android.angle.cts.AngleEnd2EndHostTest.BasicUniformUsageTest#Integer/ES2_Vulkan
        // |            Package name                | |     Class name    | |  Method name   |
        //
        // On Android Test Investigate webpage, the beginning of TestDescription stringified output
        // until the last period character before the '#' character is used as the package name.
        // The rest of string until hitting the '#' character is used as the class name to group
        // method names on ATI webpage. See above.
        int indexOfFirstPeriod = testName.indexOf('.');
        assertFalse(indexOfFirstPeriod == -1);
        final String packageAndClassName =
                getClass().getCanonicalName() + '.' + testName.substring(0, indexOfFirstPeriod);
        final String methodName = testName.substring(indexOfFirstPeriod + 1);
        return new TestDescription(packageAndClassName, methodName);
    }

    private boolean selectAngleAsGlDriver() throws DeviceNotAvailableException {
        boolean result = false;
        try {
            mAngleGlDriverSelectionPkgs = getGlobalSetting(mDevice, SETTINGS_GLOBAL_DRIVER_PKGS);
            mAngleGlDriverSelectionValues =
                    getGlobalSetting(mDevice, SETTINGS_GLOBAL_DRIVER_VALUES);
            setGlobalSetting(mDevice, SETTINGS_GLOBAL_DRIVER_PKGS, ANGLE_E2E_TEST_PKG_NAME);
            setGlobalSetting(mDevice, SETTINGS_GLOBAL_DRIVER_VALUES, ANGLE_DRIVER_NAME);
            final String pkgs = getGlobalSetting(mDevice, SETTINGS_GLOBAL_DRIVER_PKGS);
            final String values = getGlobalSetting(mDevice, SETTINGS_GLOBAL_DRIVER_VALUES);
            result = pkgs.equals(ANGLE_E2E_TEST_PKG_NAME) && values.equals(ANGLE_DRIVER_NAME);
        } catch (DeviceNotAvailableException e) {
            throw e;
        } catch (Exception e) {
            CLog.e(
                    TAG,
                    "Exception occurred while selecting ANGLE for the test "
                            + ANGLE_E2E_TEST_PKG_NAME
                            + ": %s",
                    e);
            return false;
        }
        return result;
    }

    private void restoreSetting(String key, String value) throws DeviceNotAvailableException {
        if (value == null) {
            return;
        }
        try {
            setGlobalSetting(mDevice, key, value);
        } catch (DeviceNotAvailableException e) {
            throw e;
        } catch (Exception e) {
            CLog.e("Error restoring setting(%s=%s): %s", key, value, e);
        }
    }

    private void cleanUpAngleGLSettings() throws DeviceNotAvailableException {
        restoreSetting(SETTINGS_GLOBAL_DRIVER_PKGS, mAngleGlDriverSelectionPkgs);
        restoreSetting(SETTINGS_GLOBAL_DRIVER_VALUES, mAngleGlDriverSelectionValues);
    }

    private boolean isVirtualDevice() throws DeviceNotAvailableException {
        return Objects.equals(mDevice.getProperty("ro.hardware.virtual_device"), "1");
    }

    private boolean isHandheld(ITestDevice device) throws DeviceNotAvailableException {
        // "Handheld" is defined as NOT being any other specific form factor.
        return !com.android.compatibility.common.util.FeatureUtil.isTV(device)
                && !com.android.compatibility.common.util.FeatureUtil.isWatch(device)
                && !com.android.compatibility.common.util.FeatureUtil.isAutomotive(device)
                && !com.android.compatibility.common.util.FeatureUtil.isXrHeadset(device)
                && !com.android.compatibility.common.util.FeatureUtil.hasSystemFeature(
                        device, FEATURE_PC);
    }

    private Path getDeviceFilePath(String filename) {
        Path outputPath = Paths.get(OUTPUT_DIRECTORY);
        return outputPath.resolve(filename);
    }

    private Optional<JSONObject> getTestResults() throws DeviceNotAvailableException {
        String testResultsPath = getDeviceFilePath(RESULTS_FILE_NAME).toString();

        String resultString = mDevice.pullFileContents(testResultsPath);
        if (resultString == null || resultString.isEmpty()) {
            CLog.e(TAG, "Error reading results file: '" + testResultsPath + "'");
            return Optional.empty();
        }

        try {
            return Optional.of(new JSONObject(new JSONTokener(resultString)));
        } catch (JSONException e) {
            CLog.e(TAG, "Failed to parse JSON: %s", e);
            CLog.e(TAG, "Results string: '" + resultString + "'");
            return Optional.empty();
        }
    }

    private void collectDeviceLogs(ITestInvocationListener listener)
            throws DeviceNotAvailableException {
        // Separate try-catch blocks so we collect as many logs as are available, without them
        // affecting each other.
        final String stdoutPath = getDeviceFilePath(STDOUT_FILE_NAME).toString();
        final File stdoutFile = mDevice.pullFile(stdoutPath);
        if (stdoutFile != null) {
            try (FileInputStreamSource data = new FileInputStreamSource(stdoutFile)) {
                listener.testLog("out", LogDataType.TEXT, data);
            }
        }

        final String resultsPath = getDeviceFilePath(RESULTS_FILE_NAME).toString();
        final File resultsFile = mDevice.pullFile(resultsPath);
        if (resultsFile != null) {
            try (FileInputStreamSource data = new FileInputStreamSource(resultsFile)) {
                listener.testLog("output", LogDataType.JSON, data);
            }
        }
    }

    private void parseResults(ITestInvocationListener listener, JSONObject jsonOutput) {
        class TestResult {
            private final String mTestName;
            private final String mActual;
            private final String mExpected;

            TestResult(String testNameIn, String actualIn, String expectedIn) {
                mTestName = testNameIn;
                mActual = actualIn;
                mExpected = expectedIn;
            }

            public String toString() {
                return mTestName + " actual: " + mActual + " expected: " + mExpected;
            }
        }

        final HashMap<String, TestResult> testResults = new HashMap<>();

        // Build up a map of test name:result, so we can know we have good data before "starting"
        // the test run and recording results.
        try {
            JSONObject tests = jsonOutput.getJSONObject("tests");
            Iterator<String> keys = tests.keys();
            while (keys.hasNext()) {
                String testName = keys.next();
                JSONObject testResult = tests.getJSONObject(testName);
                String actual = testResult.getString("actual");
                String expected = testResult.getString("expected");
                testResults.put(testName, new TestResult(testName, actual, expected));
            }
        } catch (JSONException e) {
            // Mark the whole invocation as failed, since we haven't started recording the test
            // results yet.
            String errorMsg = String.format("Failed to parse test results JSON: %s", e);
            FailureDescription failure =
                    FailureDescription.create(errorMsg)
                            .setErrorIdentifier(TestErrorIdentifier.OUTPUT_PARSER_ERROR);
            listener.invocationFailed(failure);
            return;
        }

        // We have valid results, so "start" the test run.
        // TODO(b/432021211): Get the number of tests from the device before running the tests, so
        // we can validate everything ran as expected.
        listener.testRunStarted("CtsAngleEnd2EndTestCases", testResults.size());

        // Record the available test results.
        for (Map.Entry<String, TestResult> testResult : testResults.entrySet()) {
            TestResult result = testResult.getValue();
            final TestDescription testId = createTestDescription(result.mTestName);

            listener.testStarted(testId);

            // We don't want testSkipped() here, because "skipped" in tradefed implies it was
            // unexpected, which is not the case for the ANGLE end2end tests. We do actually
            // want to fully ignore any SKIP results.
            if (result.mActual.equals("SKIP")) {
                listener.testIgnored(testId);
            } else if (!result.mActual.equals("PASS") && result.mExpected.equals("PASS")) {
                listener.testFailed(testId, result.toString());
            }

            listener.testEnded(testId, new HashMap<String, Metric>());
        }

        // Mark the run as failed if it was interrupted.
        try {
            if (jsonOutput.getBoolean("interrupted")) {
                String errorLog = "ANGLE end2end tests were interrupted!";
                listener.testRunFailed(errorLog);
            }
        } catch (JSONException e) {
            String errorLog = String.format("Failed to parse test results JSON: %s", e);
            listener.testRunFailed(errorLog);
        }

        // The "start" must be balanced with an "end".
        listener.testRunEnded(
                System.currentTimeMillis() - mStartTime, new HashMap<String, Metric>());
    }

    /**
     * Parses the test list from the stdout file (out.txt).
     *
     * <p>The out.txt file is expected to contain the standard hierarchical GoogleTest list where
     * test suites end with a period and test cases are indented. Parameterized tests may include
     * comments starting with a '#' character.
     *
     * <pre>
     * Example format:
     * ... other logs ...
     * ActiveTextureCacheTest.
     *   UniformChangeUpdatesActiveTextureCache/ES2_Vulkan
     *   UniformChangeUpdatesActiveTextureCache/ES3_Vulkan
     *   HypotheticalTest/0  # GetParam() = ...
     * ... other logs ...
     * </pre>
     *
     * @param file The file containing the test list.
     * @return A list of parsed test names.
     * @throws IOException If an I/O error occurs reading from the file.
     */
    List<String> extractTestNamesFromFile(File file) throws IOException {
        List<String> testNames = new ArrayList<>();
        String currentSuite = "";

        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty() && line.charAt(0) != ' ' && line.endsWith(".")) {
                    String trimmed = line.trim();
                    if (!trimmed.contains(" ")) {
                        currentSuite = trimmed;
                    }
                } else if (line.startsWith("  ") && !currentSuite.isEmpty()) {
                    String testMethod = line.split("#")[0].trim();
                    if (!testMethod.isEmpty() && !testMethod.contains(" ")) {
                        testNames.add(currentSuite + testMethod);
                    }
                }
            }
        }
        return testNames;
    }

    // TODO(b/452136647): Support outputting the list of tests into the output.json in ANGLE E2E
    // GoogleTest harness w/ --gtest_list_tests flag specified.
    /**
     * Finds the stdout file (out.txt), extracts the test names, and reports them to the listener.
     *
     * @param listener The test invocation listener.
     * @return true if the test list was successfully parsed and reported, false otherwise.
     */
    private boolean parseListResults(ITestInvocationListener listener)
            throws DeviceNotAvailableException {
        File stdoutFile = null;
        final String stdoutPath = getDeviceFilePath(STDOUT_FILE_NAME).toString();
        stdoutFile = mDevice.pullFile(stdoutPath);
        if (stdoutFile == null) {
            CLog.e(TAG, "Failed to read log file: %s", stdoutPath);
            return false;
        }
        List<String> testNames;
        try {
            testNames = extractTestNamesFromFile(stdoutFile);
        } catch (IOException e) {
            CLog.e(TAG, "Failed to parse log file: %s", e);
            return false;
        } finally {
            if (stdoutFile != null) {
                stdoutFile.delete();
            }
        }
        // Record the list result.
        listener.testRunStarted("CtsAngleEnd2EndTestCases", testNames.size());
        for (String testName : testNames) {
            final TestDescription testId = createTestDescription(testName);
            listener.testStarted(testId);
            listener.testEnded(testId, new HashMap<String, Metric>());
        }
        listener.testRunEnded(
                System.currentTimeMillis() - mStartTime, new HashMap<String, Metric>());
        return true;
    }

    private boolean isAngleDefaultDriver() throws DeviceNotAvailableException {
        String eglDriver = mDevice.executeShellCommand("getprop ro.hardware.egl").trim();
        return eglDriver.equals("angle");
    }

    int getClampedTimeoutMinutes() {
        int maxAllowedMinutes =
                mAllowUnboundedTimeouts ? Integer.MAX_VALUE : DEFAULT_MAX_TIMEOUT_MINUTES;
        return Math.max(1, Math.min(mCtsModuleTimeoutMinutes, maxAllowedMinutes));
    }

    String buildGtestFilterString() {
        String gtestFilter = String.join("*:", mIncludeFilters);
        if (gtestFilter.isEmpty()) {
            gtestFilter = mGtestFilter;
        } else {
            gtestFilter += "*:" + mGtestFilter;
        }
        return gtestFilter;
    }

    /** {@inheritDoc} */
    @Override
    public void run(ITestInvocationListener listener) throws DeviceNotAvailableException {
        mStartTime = System.currentTimeMillis();

        if (isVirtualDevice()) {
            CLog.i("Skipping invocation: Running on a virtual device");
            listener.invocationSkipped(new SkipReason("Skip test on virtual devices", ""));
            return;
        }

        if (!isAngleDefaultDriver()) {
            if (!isHandheld(mDevice)) {
                CLog.i("Skipping invocation: device is not handheld.");
                listener.invocationSkipped(new SkipReason("Device is not handheld", ""));
                return;
            }

            if (mSkipApiLevelCheck
                    || PropertyUtil.getVsrApiLevel(mDevice) >= MINIMUM_VENDOR_API_LEVEL) {
                if (!selectAngleAsGlDriver()) {
                    final String errorMsg = "Failed to select ANGLE as the GL driver for the test";
                    CLog.e("Invocation failed: " + errorMsg);
                    FailureDescription failure =
                            FailureDescription.create(errorMsg)
                                    .setErrorIdentifier(TestErrorIdentifier.TEST_ABORTED);
                    listener.invocationFailed(failure);
                    return;
                }
            } else {
                final String errorMsg =
                        "ANGLE is not the system driver, vendor API level is "
                                + PropertyUtil.getVsrApiLevel(mDevice);
                CLog.i("Skipping invocation: " + errorMsg);
                listener.invocationSkipped(new SkipReason(errorMsg, ""));
                return;
            }
        }

        boolean deviceLost = false;
        try {
            // Delete stale test results from old runs.
            // Note we are only deleting the results file.
            // Leave stdout for `AngleEnd2EndTestsHelper`.
            Path testResultsPath = getDeviceFilePath(RESULTS_FILE_NAME);
            mDevice.deleteFile(testResultsPath.toString());

            if (!mOverrideExpectationsFile.isEmpty()) {
                // Note: This hardcoded path must match the destination path configured
                // by the FilePusher target_preparer in external/angle/android/cts/AndroidTest.xml.
                // The default expectation file will be restored on each invocation of the test.
                final String defaultExpectationsPath =
                        "/sdcard/chromium_tests_root/src/tests/"
                                + "angle_end2end_tests_expectations.txt";
                if (!mDevice.doesFileExist(mOverrideExpectationsFile)) {
                    throw new IllegalArgumentException(
                            "Override expectations file not found on device: "
                                    + mOverrideExpectationsFile);
                }
                CLog.i("Overriding ANGLE test expectations with: " + mOverrideExpectationsFile);
                // This overwritten file is ephemeral. It will be replaced by the default
                // expectations and cleaned up natively by AndroidTest.xml on each test invocation.
                mDevice.executeShellCommand(
                        "cp " + mOverrideExpectationsFile + " " + defaultExpectationsPath);
            }

            // We don't have feedback for individual test progress, so set all the timeouts to the
            // Enforce safety limits: Min 1 min, Max 240 mins (4 hours)
            int clampedTimeoutMinutes = getClampedTimeoutMinutes();

            CLog.i("CTS module timeout: %d minutes.", clampedTimeoutMinutes);

            if (mCtsModuleTimeoutMinutes > DEFAULT_MAX_TIMEOUT_MINUTES) {
                if (mAllowUnboundedTimeouts) {
                    CLog.w(
                            "Unsafe timeout enabled: CTS module timeout set to unbounded %d"
                                    + " minutes.",
                            clampedTimeoutMinutes);
                } else {
                    CLog.w(
                            "Requested timeout (%d minutes) exceeds safety cap. Clamped to %d"
                                    + " minutes.",
                            mCtsModuleTimeoutMinutes, DEFAULT_MAX_TIMEOUT_MINUTES);
                    CLog.w(
                            "To allow timeouts > "
                                    + DEFAULT_MAX_TIMEOUT_MINUTES
                                    + " minutes, you must also set"
                                    + " --allow-unbounded-timeouts true.");
                }
            }
            Duration timeout = Duration.ofMinutes(clampedTimeoutMinutes);
            DeviceTestRunOptions opts = new DeviceTestRunOptions(ANGLE_E2E_TEST_PKG_NAME);
            opts.setTestClassName("com.android.angle.test.AngleEnd2EndTest");
            opts.setTestMethodName("testAngleEnd2End");
            opts.setTestTimeoutMs(timeout.toMillis());
            opts.setMaxTimeToOutputMs(timeout.toMillis());
            opts.setMaxInstrumentationTimeoutMs(timeout.toMillis());
            String gtestFilter = buildGtestFilterString();
            CLog.d(TAG, "gtest_filter: \"" + gtestFilter + "\"");
            if (!gtestFilter.isEmpty()) {
                // Skip sending an arg if it's an empty string to avoid causing the invocation
                // error.
                opts.addInstrumentationArg("gtest_filter", gtestFilter);
            }
            if (mCollectTestsOnly) {
                runCollectTestsOnly(opts, listener);
            } else {
                runTests(opts, listener);
            }

            collectDeviceLogs(listener);

            if (mCollectTestsOnly) {
                if (!parseListResults(listener)) {
                    final String errorMsg = "Failed to parse the list of tests";
                    FailureDescription failure =
                            FailureDescription.create(errorMsg)
                                    .setErrorIdentifier(TestErrorIdentifier.OUTPUT_PARSER_ERROR);
                    listener.invocationFailed(failure);
                }
            } else {
                Optional<JSONObject> testResults = getTestResults();
                if (testResults.isEmpty()) {
                    final String errorMsg = "Failed to get test results";
                    // Mark the whole invocation as failed, since we haven't started recording
                    // the
                    // test results yet.
                    FailureDescription failure =
                            FailureDescription.create(errorMsg)
                                    .setErrorIdentifier(TestErrorIdentifier.OUTPUT_PARSER_ERROR);
                    listener.invocationFailed(failure);
                } else {
                    parseResults(listener, testResults.get());
                }
            }
        } catch (DeviceNotAvailableException e) {
            deviceLost = true;
            // Only handle DeviceNotAvailableException and mark the whole invocation as failed,
            // since it means we can't get any device logs or results to parse for pass/fail/crash.
            String errorMsg = String.format("Device lost: %s", e);
            FailureDescription failure =
                    FailureDescription.create(errorMsg)
                            .setErrorIdentifier(TestErrorIdentifier.TEST_ABORTED)
                            .setCause(e);
            listener.invocationFailed(failure);
            throw e;
        } finally {
            if (!deviceLost) {
                cleanUpAngleGLSettings();
            }
        }
    }

    void runCollectTestsOnly(DeviceTestRunOptions opts, ITestInvocationListener listener)
            throws DeviceNotAvailableException {
        // Pass along any value to avoid causing the invocation error, the recipitent side
        // only checks if the argument is null or not.
        opts.addInstrumentationArg("collect_test_only", "1");
        runDeviceTests(opts);
    }

    void runTests(DeviceTestRunOptions opts, ITestInvocationListener listener)
            throws DeviceNotAvailableException {
        runDeviceTests(opts);
    }

    /** {@inheritDoc} */
    @Override
    public void addIncludeFilter(String filter) {
        mIncludeFilters.add(filter);
    }

    /** {@inheritDoc} */
    @Override
    public void addAllIncludeFilters(Set<String> filters) {
        mIncludeFilters.addAll(filters);
    }

    /** {@inheritDoc} */
    @Override
    public Set<String> getIncludeFilters() {
        return mIncludeFilters;
    }

    /** {@inheritDoc} */
    @Override
    public void clearIncludeFilters() {
        mIncludeFilters.clear();
    }

    /** {@inheritDoc} */
    @Override
    public void addExcludeFilter(String filter) {
        CLog.w(TAG, "Unexpected use of addExcludeFilter()");
        mExcludeFilters.add(filter);
    }

    /** {@inheritDoc} */
    @Override
    public void addAllExcludeFilters(Set<String> filters) {
        if (!filters.isEmpty()) {
            CLog.w(TAG, "Unexpected use of addAllExcludeFilters()");
        }
        mExcludeFilters.addAll(filters);
    }

    /** {@inheritDoc} */
    @Override
    public Set<String> getExcludeFilters() {
        CLog.w(TAG, "Unexpected use of getExcludeFilters()");
        return mExcludeFilters;
    }

    /** {@inheritDoc} */
    @Override
    public void clearExcludeFilters() {
        CLog.w(TAG, "Unexpected use of clearExcludeFilters()");
        mExcludeFilters.clear();
    }
}
