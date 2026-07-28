/*
 * Copyright (C) 2026 The Android Open Source Project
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.android.tradefed.config.OptionSetter;
import com.android.tradefed.device.DeviceNotAvailableException;
import com.android.tradefed.device.ITestDevice;
import com.android.tradefed.result.ITestInvocationListener;
import com.android.tradefed.result.TestDescription;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.InOrder;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.List;

@RunWith(JUnit4.class)
public class AngleEnd2EndHostUnitTest {

    private AngleEnd2EndHostTest mTest;
    private File mTempFile;
    private ITestDevice mMockDevice;
    private ITestInvocationListener mMockListener;

    @Before
    public void setUp() throws Exception {
        mTest = new AngleEnd2EndHostTest();
        mTempFile = File.createTempFile("angle_test_list", ".txt");
        mMockDevice = mock(ITestDevice.class);
        mMockListener = mock(ITestInvocationListener.class);
    }

    @After
    public void tearDown() {
        if (mTempFile != null && mTempFile.exists()) {
            mTempFile.delete();
        }
    }

    @Test
    public void testCreateTestDescription() {
        String testName = "BasicUniformUsageTest.Integer/ES2_Vulkan";
        TestDescription description = mTest.createTestDescription(testName);

        // Verify the package name and class name correctly splits on the first period.
        assertEquals(
                "com.android.angle.cts.AngleEnd2EndHostTest.BasicUniformUsageTest",
                description.getClassName());
        // Verify the method name correctly contains the test parameter payload.
        assertEquals("Integer/ES2_Vulkan", description.getTestName());
    }

    @Test
    public void testExtractTestNamesFromFile() throws IOException {
        String mockStdout =
                """
                ... some trace logs ...
                ActiveTextureCacheTest.
                  UniformChangeUpdatesActiveTextureCache/ES2_Vulkan
                  UniformChangeUpdatesActiveTextureCache/ES3_Vulkan
                AddMockTextureNoRenderTargetTest.
                  NoProgramOutputWorkaround/ES2_Vulkan
                HypotheticalTest/0  # GetParam() = ...
                HypotheticalTest.
                  TestOne
                  TestTwo
                ... some trace logs ...
                """;

        try (FileWriter writer = new FileWriter(mTempFile)) {
            writer.write(mockStdout);
        }

        List<String> names = mTest.extractTestNamesFromFile(mTempFile);

        assertEquals(5, names.size());
        assertTrue(
                names.contains(
                        "ActiveTextureCacheTest.UniformChangeUpdatesActiveTextureCache"
                                + "/ES2_Vulkan"));
        assertTrue(
                names.contains(
                        "ActiveTextureCacheTest.UniformChangeUpdatesActiveTextureCache"
                                + "/ES3_Vulkan"));
        assertTrue(
                names.contains(
                        "AddMockTextureNoRenderTargetTest.NoProgramOutputWorkaround/ES2_Vulkan"));
        assertTrue(names.contains("HypotheticalTest.TestOne"));
        assertTrue(names.contains("HypotheticalTest.TestTwo"));
    }

    @Test
    public void testGetClampedTimeoutMinutes_DefaultCap() throws Exception {
        OptionSetter setter = new OptionSetter(mTest);
        setter.setOptionValue("cts-module-timeout-minutes", "300");

        // It should clamp to DEFAULT_MAX_TIMEOUT_MINUTES since unbounded timeouts are disabled by
        // default.
        assertEquals(
                AngleEnd2EndHostTest.DEFAULT_MAX_TIMEOUT_MINUTES, mTest.getClampedTimeoutMinutes());
    }

    @Test
    public void testGetClampedTimeoutMinutes_UnderCap() throws Exception {
        OptionSetter setter = new OptionSetter(mTest);
        setter.setOptionValue("cts-module-timeout-minutes", "75");

        // 75 is below DEFAULT_MAX_TIMEOUT_MINUTES, so it should not be clamped.
        assertEquals(75, mTest.getClampedTimeoutMinutes());
    }

    @Test
    public void testGetClampedTimeoutMinutes_Unbounded() throws Exception {
        OptionSetter setter = new OptionSetter(mTest);
        setter.setOptionValue("cts-module-timeout-minutes", "1000");
        setter.setOptionValue("allow-unbounded-timeouts", "true");

        // Safety cap is bypassed, should return 1000.
        assertEquals(1000, mTest.getClampedTimeoutMinutes());
    }

    @Test
    public void testGetClampedTimeoutMinutes_BelowMinimum() throws Exception {
        OptionSetter setter = new OptionSetter(mTest);

        // 0 should clamp up to 1
        setter.setOptionValue("cts-module-timeout-minutes", "0");
        assertEquals(1, mTest.getClampedTimeoutMinutes());

        // Negative values should also clamp up to 1
        setter.setOptionValue("cts-module-timeout-minutes", "-5");
        assertEquals(1, mTest.getClampedTimeoutMinutes());
    }

    @Test
    public void testBuildGtestFilterString_NoFilters() throws Exception {
        assertEquals("", mTest.buildGtestFilterString());
    }

    @Test
    public void testBuildGtestFilterString_OnlyGtestFilter() throws Exception {
        OptionSetter setter = new OptionSetter(mTest);
        setter.setOptionValue("gtest_filter", "MyTest.One");
        assertEquals("MyTest.One", mTest.buildGtestFilterString());
    }

    @Test
    public void testBuildGtestFilterString_OnlyIncludeFilters() throws Exception {
        mTest.addIncludeFilter("SuiteA");
        // TODO: The resulting string has a dangling colon ("SuiteA*:").
        // This is not ideal because it relies on concatenating an empty mGtestFilter side effect.
        // It should be fixed by handling an empty mGtestFilter cleanly.
        // We assert this strictly to document the current behavior.
        assertEquals("SuiteA*:", mTest.buildGtestFilterString());
    }

    @Test
    public void testBuildGtestFilterString_MultipleIncludeFilters() throws Exception {
        mTest.addIncludeFilter("SuiteA");
        mTest.addIncludeFilter("SuiteB");
        String result = mTest.buildGtestFilterString();
        // HashSet ordering is non-deterministic
        assertTrue(result.equals("SuiteA*:SuiteB*:") || result.equals("SuiteB*:SuiteA*:"));
    }

    @Test
    public void testBuildGtestFilterString_IncludeFiltersAndEmptyGtestFilter() throws Exception {
        mTest.addIncludeFilter("SuiteA");
        OptionSetter setter = new OptionSetter(mTest);
        setter.setOptionValue("gtest_filter", "");
        assertEquals("SuiteA*:", mTest.buildGtestFilterString());
    }

    @Test
    public void testBuildGtestFilterString_IncludeFiltersAndGtestFilter() throws Exception {
        mTest.addIncludeFilter("SuiteA");
        OptionSetter setter = new OptionSetter(mTest);
        setter.setOptionValue("gtest_filter", "-ExcludeThis");
        assertEquals("SuiteA*:-ExcludeThis", mTest.buildGtestFilterString());
    }

    @Test
    public void testBuildGtestFilterString_MultipleIncludeFiltersAndGtestFilter() throws Exception {
        mTest.addIncludeFilter("SuiteA");
        mTest.addIncludeFilter("SuiteB");
        OptionSetter setter = new OptionSetter(mTest);
        setter.setOptionValue("gtest_filter", "-ExcludeThis");
        String result = mTest.buildGtestFilterString();
        assertTrue(
                result.equals("SuiteA*:SuiteB*:-ExcludeThis")
                        || result.equals("SuiteB*:SuiteA*:-ExcludeThis"));
    }

    private void prepareMockDeviceForRun() throws Exception {
        mTest.setDevice(mMockDevice);

        OptionSetter setter = new OptionSetter(mTest);
        setter.setOptionValue("skip-api-level-check", "true");

        // Setup common device conditions to enter the main test block
        when(mMockDevice.getProperty(anyString())).thenReturn("35");
        when(mMockDevice.getProperty("ro.hardware.virtual_device")).thenReturn("0");
        when(mMockDevice.executeShellCommand(anyString())).thenReturn("");
        when(mMockDevice.getSetting(eq("global"), anyString())).thenReturn("null");
        when(mMockDevice.getSetting(eq("global"), eq("angle_gl_driver_selection_pkgs")))
                .thenReturn("null", "com.android.angle.test");
        when(mMockDevice.getSetting(eq("global"), eq("angle_gl_driver_selection_values")))
                .thenReturn("null", "angle");
    }

    @Test
    public void testRun_UnexpectedException_CleansUpState() throws Exception {
        prepareMockDeviceForRun();

        // Given that we throw an unexpected exception inside the try block
        doThrow(new IllegalArgumentException("Simulated unexpected exception"))
                .when(mMockDevice)
                .deleteFile(anyString());

        // When
        assertThrows(IllegalArgumentException.class, () -> mTest.run(mMockListener));

        // Then verify that the settings were first changed to ANGLE ...
        InOrder inOrder = inOrder(mMockDevice);
        inOrder.verify(mMockDevice, times(1))
                .setSetting("global", "angle_gl_driver_selection_pkgs", "com.android.angle.test");
        inOrder.verify(mMockDevice, times(1))
                .setSetting("global", "angle_gl_driver_selection_values", "angle");

        // ... and then verify that cleanUpAngleGLSettings ran and restored the settings
        inOrder.verify(mMockDevice, times(1))
                .setSetting("global", "angle_gl_driver_selection_pkgs", "\"\"");
        inOrder.verify(mMockDevice, times(1))
                .setSetting("global", "angle_gl_driver_selection_values", "\"\"");
    }

    @Test
    public void testRun_DeviceNotAvailableException_SkipsCleanup() throws Exception {
        prepareMockDeviceForRun();

        // Given that we throw DeviceNotAvailableException
        doThrow(new DeviceNotAvailableException("Simulated device lost", "serial"))
                .when(mMockDevice)
                .deleteFile(anyString());

        // When
        assertThrows(DeviceNotAvailableException.class, () -> mTest.run(mMockListener));

        // Then verify that the settings were first changed to ANGLE ...
        verify(mMockDevice, times(1))
                .setSetting("global", "angle_gl_driver_selection_pkgs", "com.android.angle.test");
        verify(mMockDevice, times(1))
                .setSetting("global", "angle_gl_driver_selection_values", "angle");

        // ... but cleanUpAngleGLSettings did NOT run and did NOT restore the settings
        verify(mMockDevice, never()).setSetting("global", "angle_gl_driver_selection_pkgs", "\"\"");
        verify(mMockDevice, never())
                .setSetting("global", "angle_gl_driver_selection_values", "\"\"");
    }
}
