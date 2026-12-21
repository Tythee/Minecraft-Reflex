package io.tythee.warp;

//? if gte_26_3 {
import com.mojang.renderpearl.api.textures.GpuTexture;
import io.tythee.ReflexClient;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Iris 光影管线零编译依赖桥接（MC 26.4）。
 *
 * <p>当 Iris 安装且当前激活了 {@code IrisRenderingPipeline} 时，反射读取其 {@code RenderTargets}
 * 中现成的两份深度图：
 * <ul>
 *   <li>{@code getDepthTextureNoTranslucents()}（{@code depthtex1}：不透明世界 + 固体手部）；</li>
 *   <li>{@code getDepthTextureNoHand()}（{@code depthtex2}：不透明世界，不含手部）。</li>
 * </ul>
 * 在 Iris 1.12.4 的渲染顺序中，{@code noHand} 与 {@code noTranslucents} 之间只绘制了
 * {@code HandRenderer#renderSolid}，因此 {@code abs(depthtex1 - depthtex2) > 1e-5}
 * 是不受水体/玻璃干扰的像素级精确手部掩码。</p>
 */
public final class IrisDepthBridge {
    public static final class IrisDepthSnapshot {
        public boolean irisActive;
        public GpuTexture noTranslucentsDepth;
        public GpuTexture noHandDepth;

        public void reset() {
            this.irisActive = false;
            this.noTranslucentsDepth = null;
            this.noHandDepth = null;
        }
    }

    private static boolean initialized = false;
    private static boolean irisPresent = false;
    private static Method irisGetPipelineManager = null;
    private static Method pipelineManagerGetNullable = null;
    private static Class<?> irisRenderingPipelineClass = null;
    private static Field pipelineRenderTargetsField = null;
    private static Method renderTargetsNoTranslucents = null;
    private static Method renderTargetsNoHand = null;

    private IrisDepthBridge() {
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            Class<?> irisClass = Class.forName("net.irisshaders.iris.Iris");
            irisGetPipelineManager = irisClass.getMethod("getPipelineManager");
            Class<?> pmClass = Class.forName("net.irisshaders.iris.pipeline.PipelineManager");
            pipelineManagerGetNullable = pmClass.getMethod("getPipelineNullable");
            irisRenderingPipelineClass = Class.forName("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
            pipelineRenderTargetsField = irisRenderingPipelineClass.getDeclaredField("renderTargets");
            pipelineRenderTargetsField.setAccessible(true);
            Class<?> rtClass = Class.forName("net.irisshaders.iris.targets.RenderTargets");
            renderTargetsNoTranslucents = rtClass.getMethod("getDepthTextureNoTranslucents");
            renderTargetsNoHand = rtClass.getMethod("getDepthTextureNoHand");
            irisPresent = true;
            ReflexClient.LOGGER.info("[Reflex FrameWarp] 已探测到 Iris 光影管线，启用 depthtex1/depthtex2 像素级手部抠图适配");
        } catch (ClassNotFoundException ignored) {
            irisPresent = false;
        } catch (Throwable t) {
            irisPresent = false;
            ReflexClient.LOGGER.warn("[Reflex FrameWarp] Iris 深度反射初始化失败，将按原版深度路径处理: {}", t.toString());
        }
    }

    /**
     * 零分配快检当前是否处于激活的 Iris 光影管线（供超视场手部 FOV 同步等前置决策使用）。
     */
    public static boolean isIrisPipelineActive() {
        ensureInitialized();
        if (!irisPresent) {
            return false;
        }
        try {
            Object pm = irisGetPipelineManager.invoke(null);
            if (pm == null) {
                return false;
            }
            Object pipeline = pipelineManagerGetNullable.invoke(pm);
            return pipeline != null && irisRenderingPipelineClass.isInstance(pipeline);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 探测当前帧是否处于激活的 Iris 光影管线，并填充 {@code out} 中的两张深度图句柄。
     */
    public static boolean queryIrisDepths(IrisDepthSnapshot out) {
        out.reset();
        ensureInitialized();
        if (!irisPresent) {
            return false;
        }
        try {
            Object pm = irisGetPipelineManager.invoke(null);
            if (pm == null) {
                return false;
            }
            Object pipeline = pipelineManagerGetNullable.invoke(pm);
            if (pipeline == null || !irisRenderingPipelineClass.isInstance(pipeline)) {
                return false;
            }
            Object rt = pipelineRenderTargetsField.get(pipeline);
            if (rt == null) {
                return false;
            }
            Object noTrans = renderTargetsNoTranslucents.invoke(rt);
            Object noHand = renderTargetsNoHand.invoke(rt);
            if (noTrans instanceof GpuTexture && noHand instanceof GpuTexture) {
                GpuTexture t1 = (GpuTexture) noTrans;
                GpuTexture t2 = (GpuTexture) noHand;
                if (!t1.isClosed() && !t2.isClosed()) {
                    out.irisActive = true;
                    out.noTranslucentsDepth = t1;
                    out.noHandDepth = t2;
                    return true;
                }
            }
            // 某些极简光影可能未创建分离深度图，仍标记 irisActive=true 以便跳过原版 render3dHud 手部检测
            out.irisActive = true;
            return true;
        } catch (Throwable ignored) {
            out.reset();
            return false;
        }
    }
}
//?}