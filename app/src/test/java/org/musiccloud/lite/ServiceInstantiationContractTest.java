package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.AppComponentFactory;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * 针对 Android 9 组件工厂路径的回归测试：
 * 1.0.0 的 PlaybackService / DownloadService 是包内可见，系统通过 AppComponentFactory（实际合并清单为
 * androidx.core.app.CoreComponentFactory）反射实例化时会抛 IllegalAccessException。
 * 这里直接走真实组件工厂，而不是 Robolectric.buildService（后者会绕过访问检查）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class ServiceInstantiationContractTest {
    @Test
    public void servicesArePublicAndInstantiableThroughFrameworkAndAndroidXFactories() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        for (Class<? extends Service> type : new Class[]{PlaybackService.class, DownloadService.class}) {
            assertTrue(type.getName() + " 必须是 public class", Modifier.isPublic(type.getModifiers()));
            Constructor<?> constructor = type.getDeclaredConstructor();
            assertTrue(type.getName() + " 无参构造器必须是 public", Modifier.isPublic(constructor.getModifiers()));
            assertEquals(0, constructor.getParameterCount());

            Intent intent = new Intent(app, type);
            Service framework = new AppComponentFactory().instantiateService(type.getClassLoader(), type.getName(), intent);
            assertNotNull("AppComponentFactory 应能创建 " + type.getSimpleName(), framework);
            assertTrue(type.isInstance(framework));

            Service androidX = instantiateViaAndroidXFactory(type.getClassLoader(), type.getName(), intent);
            assertNotNull("CoreComponentFactory 应能创建 " + type.getSimpleName(), androidX);
            assertTrue(type.isInstance(androidX));
        }
    }

    @Test
    public void factoriesRejectPackagePrivateServiceProvingThisTestCatchesTheOriginalBug() {
        Intent intent = new Intent();
        try {
            new AppComponentFactory().instantiateService(PackagePrivateService.class.getClassLoader(),
                    PackagePrivateService.class.getName(), intent);
            fail("包内可见的 Service 经 AppComponentFactory 必须失败（1.0.0 的回归场景）");
        } catch (IllegalAccessException expected) {
            // 期望：cannot access a member of class ... with modifiers "public"
        } catch (Exception unexpected) {
            fail("应抛 IllegalAccessException，而不是 " + unexpected);
        }
        expectIllegalAccess(PackagePrivateService.class, intent);
        // 只有 public 类且 public 无参构造器才能通过；对照 fixture 自身经反射可构造。
        assertFalse("测试夹具不应是 public", Modifier.isPublic(PackagePrivateService.class.getModifiers()));
    }

    /** androidx.core 只在运行期由 Media3/AndroidX 传递引入；测试通过反射走真实 CoreComponentFactory。 */
    private static Service instantiateViaAndroidXFactory(ClassLoader loader, String name, Intent intent) throws Exception {
        Class<?> factoryClass = Class.forName("androidx.core.app.CoreComponentFactory");
        Object factory = factoryClass.getDeclaredConstructor().newInstance();
        Method method = factoryClass.getMethod("instantiateService", ClassLoader.class, String.class, Intent.class);
        return (Service) method.invoke(factory, loader, name, intent);
    }

    private static void expectIllegalAccess(Class<?> type, Intent intent) {
        try {
            instantiateViaAndroidXFactory(type.getClassLoader(), type.getName(), intent);
            fail("包内可见的 Service 经 CoreComponentFactory 也必须失败");
        } catch (InvocationTargetException wrapped) {
            assertTrue("根因应为 IllegalAccessException，而不是 " + wrapped.getCause(),
                    wrapped.getCause() instanceof IllegalAccessException);
        } catch (Exception unexpected) {
            fail("应抛 IllegalAccessException，而不是 " + unexpected);
        }
    }

    @Test
    public void manifestKeepsServicesNotExportedAndSameComponentNames() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        ServiceInfo playback = app.getPackageManager().getServiceInfo(
                new ComponentName(app, PlaybackService.class), 0);
        ServiceInfo download = app.getPackageManager().getServiceInfo(
                new ComponentName(app, DownloadService.class), 0);
        assertNotNull(playback);
        assertNotNull(download);
        assertFalse("PlaybackService 不得导出", playback.exported);
        assertFalse("DownloadService 不得导出", download.exported);
        assertEquals("org.musiccloud.lite.PlaybackService", playback.name);
        assertEquals("org.musiccloud.lite.DownloadService", download.name);
    }

    /** 包内可见的 Service：用于证明组件工厂测试确实能捕获 1.0.0 的问题。 */
    static class PackagePrivateService extends Service {
        public PackagePrivateService() {
            super();
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }
    }
}
