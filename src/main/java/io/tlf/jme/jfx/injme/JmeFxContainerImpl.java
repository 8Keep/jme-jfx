package io.tlf.jme.jfx.injme;

import com.jme3.app.Application;
import com.jme3.app.state.AbstractAppState;
import com.jme3.app.state.AppState;
import com.jme3.app.state.AppStateManager;
import com.jme3.asset.AssetManager;
import com.jme3.input.InputManager;
import com.jme3.material.RenderState;
import com.jme3.scene.Node;
import com.jme3.scene.Spatial.CullHint;
import com.jme3.system.JmeContext;
import com.jme3.texture.Image;
import com.jme3.texture.Image.Format;
import com.jme3.texture.Texture2D;
import com.jme3.ui.Picture;
import com.sun.glass.ui.Pixels;
import com.sun.javafx.cursor.CursorFrame;
import com.sun.javafx.cursor.CursorType;
import com.sun.javafx.embed.AbstractEvents;
import com.sun.javafx.embed.EmbeddedSceneInterface;
import com.sun.javafx.embed.EmbeddedStageInterface;
import com.sun.javafx.embed.HostInterface;
import com.sun.javafx.stage.EmbeddedWindow;
import io.tlf.jme.jfx.injme.cursor.CursorDisplayProvider;
import io.tlf.jme.jfx.injme.cursor.JmeCursorProvider;
import io.tlf.jme.jfx.injme.input.JmeFXInputListener;
import io.tlf.jme.jfx.injme.util.JmeWindowUtils;
import io.tlf.jme.jfx.util.JfxPlatform;
import javafx.application.Platform;
import javafx.scene.Group;
import javafx.scene.Scene;

import java.util.concurrent.CompletableFuture;

/**
 * The container which interacts with jME and includes javaFX scene.
 *
 * @author abies / Artur Biesiadowski / JavaSaBr
 */
@SuppressWarnings("WeakerAccess")
public class JmeFxContainerImpl implements JmeFxContainer, JmeFxContainerInternal {

    private static final int MIN_RESIZE_INTERVAL = 300;

    /**
     * Build the JavaFX container for the application.
     *
     * @param application the application.
     * @param guiNode     the GUI node.
     * @return the javaFX container.
     */
    public static JmeFxContainerImpl install(final Application application, final Node guiNode) {
        return install(application, guiNode, new JmeCursorProvider(application, application.getAssetManager(),
                application.getInputManager()));
    }

    /**
     * Build the JavaFX container for the application.
     *
     * @param application    the application.
     * @param guiNode        the GUI node.
     * @param cursorProvider the cursor provider.
     * @return the javaFX container.
     */
    public static JmeFxContainerImpl install(final Application application, final Node guiNode,
                                                      final CursorDisplayProvider cursorProvider) {

        final JmeFxContainerImpl container = new JmeFxContainerImpl(application.getAssetManager(), application, cursorProvider);
        guiNode.attachChild(container.getJmeNode());

        final InputManager inputManager = application.getInputManager();
        inputManager.addRawInputListener(container.getInputListener());

        return container;
    }

    /**
     * The state to attach/detach javaFX UI.
     */
    private final AppState fxAppState = new AbstractAppState() {

        @Override
        public void cleanup() {
            if (ownsToolkit) Platform.exit();
            else JfxPlatform.runInFxThread(() -> {
                if (embeddedWindow != null) embeddedWindow.hide();
            });
            super.cleanup();
        }
    };

    private final CompletableFuture<Format> nativeFormat = new CompletableFuture<>();
    private volatile HudFrames frames;
    private boolean ownsToolkit;

    /**
     * The image node to present javaFX scene.
     */
    private final Picture picture;

    /**
     * The texture to present javaFX scene.
     */
    private final Texture2D texture;

    /**
     * The jMe context.
     */
    private final JmeContext jmeContext;

    /**
     * The jME application.
     */
    protected final Application application;

    /**
     * The current cursor provider.
     */
    protected final CursorDisplayProvider cursorProvider;

    /**
     * The host interface.
     */
    protected final HostInterface hostInterface;

    /**
     * The user input listener.
     */
    protected volatile JmeFXInputListener inputListener;

    /**
     * The current embedded stage interface.
     */
    protected volatile EmbeddedStageInterface stageInterface;

    /**
     * The current embedded scene interface.
     */
    protected volatile EmbeddedSceneInterface sceneInterface;

    /**
     * The embedded window.
     */
    protected volatile EmbeddedWindow embeddedWindow;

    /**
     * The current scene.
     */
    protected volatile Scene scene;

    /**
     * The root UI node.
     */
    protected volatile Group rootNode;

    /**
     * The time of last resized window.
     */
    protected volatile long lastResized;

    /**
     * The width of javaFX scene.
     */
    protected volatile int sceneWidth;

    /**
     * The height of javaFX scene.
     */
    protected volatile int sceneHeight;

    /**
     * The X position of this container.
     */
    protected volatile int positionX;

    /**
     * The Y position of this container.
     */
    protected volatile int positionY;

    /**
     * The flag of having focused.
     */
    protected volatile boolean focused;

    /**
     * The flag of supporting full screen.
     */
    protected volatile boolean fullScreenSupport;

    /**
     * The flag of visibility cursor.
     */
    protected volatile boolean visibleCursor;

    /**
     * The flag of enabling javaFX.
     */
    protected volatile boolean enabled;

    protected JmeFxContainerImpl(final AssetManager assetManager, final Application application,
                                 final CursorDisplayProvider cursorProvider) {
        this.initFx();
        this.positionY = -1;
        this.positionX = -1;
        this.jmeContext = application.getContext();
        this.cursorProvider = cursorProvider;
        //Preload all cursors
        for (CursorType type : CursorType.values()) {
            cursorProvider.prepare(type);
        }

        this.application = application;
        this.visibleCursor = true;
        this.inputListener = new JmeFXInputListener(this);

        final AppStateManager stateManager = application.getStateManager();
        stateManager.attach(fxAppState);

        this.hostInterface = new JmeFxHostInterface(this);
        this.picture = new JavaFxPicture(this);
        this.picture.move(0, 0, -1);
        this.picture.setPosition(0, 0);
        this.texture = new Texture2D(new Image());
        this.picture.setTexture(assetManager, texture, true);
        this.picture.getMaterial().getAdditionalRenderState().setBlendMode(RenderState.BlendMode.PremultAlpha);

        fitSceneToWindowSize();
    }

    @Override
    public void requestPreferredSize(final int width, final int height) {
    }

    @Override
    public boolean requestFocus() {
        return true;
    }

    /**
     * Sets the last timestamp of context resizing.
     *
     * @param time the last timestamp of context resizing.
     */
    private void setLastResized(final long time) {
        this.lastResized = time;
    }

    /**
     * Gets the last timestamp of context resizing.
     *
     * @return the last timestamp of context resizing.
     */
    private long getLastResized() {
        return lastResized;
    }

    @Override
    public Application getApplication() {
        return application;
    }

    @Override
    public JmeContext getJmeContext() {
        return jmeContext;
    }

    @Override
    public CursorDisplayProvider getCursorProvider() {
        return cursorProvider;
    }

    @Override
    public JmeFXInputListener getInputListener() {
        return inputListener;
    }

    /**
     * Gets the image node to present javaFX scene.
     *
     * @return the image node to present javaFX scene.
     */
    private Picture getJmeNode() {
        return picture;
    }

    @Override
    public int getPositionX() {
        return positionX;
    }

    @Override
    public void setPositionX(final int positionX) {
        this.positionX = positionX;
    }

    @Override
    public int getPositionY() {
        return positionY;
    }

    @Override
    public void setPositionY(final int positionY) {
        this.positionY = positionY;
    }

    /**
     * Gets the image node to present javaFX scene.
     *
     * @return the image node to present javaFX scene.
     */
    private Picture getPicture() {
        return picture;
    }

    @Override
    public int getSceneHeight() {
        return sceneHeight;
    }

    @Override
    public void setSceneHeight(final int sceneHeight) {
        this.sceneHeight = sceneHeight;
    }

    @Override
    public int getSceneWidth() {
        return sceneWidth;
    }

    @Override
    public void setSceneWidth(final int sceneWidth) {
        this.sceneWidth = sceneWidth;
    }

    @Override
    public float getPixelScaleFactor() {
        return 1.0F;
    }

    @Override
    public Group getRootNode() {
        return rootNode;
    }

    @Override
    public Scene getScene() {
        return scene;
    }

    @Override
    public EmbeddedSceneInterface getSceneInterface() {
        return sceneInterface;
    }

    @Override
    public void setSceneInterface(final EmbeddedSceneInterface sceneInterface) {
        this.sceneInterface = sceneInterface;
    }

    @Override
    public EmbeddedWindow getEmbeddedWindow() {
        return embeddedWindow;
    }

    @Override
    public void setEmbeddedWindow(final EmbeddedWindow embeddedWindow) {
        this.embeddedWindow = embeddedWindow;
    }

    @Override
    public EmbeddedStageInterface getStageInterface() {
        return stageInterface;
    }

    @Override
    public void setStageInterface(final EmbeddedStageInterface stageInterface) {
        this.stageInterface = stageInterface;
    }

    @Override
    public void grabFocus() {

        final EmbeddedStageInterface stageInterface = getStageInterface();
        if (isFocused() || stageInterface == null) return;

        stageInterface.setFocused(true, AbstractEvents.FOCUSEVENT_ACTIVATED);
        setFocused(true);
    }

    @Override
    public void fitSceneToWindowSize() {

        final long time = System.currentTimeMillis();
        if (time - getLastResized() < MIN_RESIZE_INTERVAL) return;

        final JmeContext jmeContext = getJmeContext();

        final int winWidth = JmeWindowUtils.getWidth(jmeContext);
        final int winHeight = JmeWindowUtils.getHeight(jmeContext);

        int width = Math.max(winWidth, 64);
        int height = Math.max(winHeight, 64);
        HudFrames old = frames;
        if (old != null && width == old.image.getWidth() && height == old.image.getHeight()) return;

        HudFrames next = new HudFrames(nativeFormat.join(), width, height);
        picture.setWidth(width);
        picture.setHeight(height);
        texture.setImage(next.image);
        frames = next;
        if (old != null) old.image.dispose();

        setSceneHeight(height);
        setSceneWidth(width);
        JfxPlatform.runInFxThread(() -> {
            if (frames != next) return;
            EmbeddedStageInterface stage = getStageInterface();
            EmbeddedSceneInterface scene = getSceneInterface();
            if (stage != null && scene != null) {
                stage.setSize(width, height);
                scene.setSize(width, height);
            }
        });

        setLastResized(time);
    }

    @Override
    public void move(final int positionX, final int positionY) {
        setPositionX(positionX);
        setPositionY(positionY);

        final EmbeddedStageInterface stageInterface = getStageInterface();
        if (stageInterface == null) {
            return;
        }

        JfxPlatform.runInFxThread(() -> stageInterface.setLocation(getPositionX(), getPositionY()));
    }

    private void initFx() {
        Runnable detect = () -> {
            switch (Pixels.getNativeFormat()) {
                case Pixels.Format.BYTE_ARGB -> nativeFormat.complete(Format.ARGB8);
                case Pixels.Format.BYTE_BGRA_PRE -> nativeFormat.complete(Format.BGRA8);
                default -> nativeFormat.completeExceptionally(
                        new IllegalArgumentException("Unsupported JavaFX pixel format"));
            }
        };
        try {
            Platform.startup(() -> {
                Platform.setImplicitExit(false);
                detect.run();
            });
            ownsToolkit = true;
        } catch (IllegalStateException alreadyStarted) {
            JfxPlatform.runInFxThread(detect);
        }
    }

    @Override
    public boolean isCovered(final int x, final int y) {
        HudFrames current = frames;
        return current != null && current.covered(x, y);
    }

    @Override
    public boolean isFocused() {
        return focused;
    }

    /**
     * @param focused true if the windows has focused.
     */
    private void setFocused(final boolean focused) {
        this.focused = focused;
    }

    /**
     * @return true if this container is supported fullscreen.
     */
    public boolean isFullScreenSupport() {
        return fullScreenSupport;
    }

    @Override
    public boolean isNeedWriteToJme() {
        HudFrames current = frames;
        return current != null && current.pending();
    }

    /**
     * @return true if the cursor is visible.
     */
    public boolean isVisibleCursor() {
        return visibleCursor;
    }

    /**
     * @param visibleCursor true if the cursor is visible.
     */
    public void setVisibleCursor(final boolean visibleCursor) {
        this.visibleCursor = visibleCursor;
    }

    @Override
    public void loseFocus() {

        final EmbeddedStageInterface stagePeer = getStageInterface();
        if (!isFocused() || stagePeer == null) return;

        stagePeer.setFocused(false, AbstractEvents.FOCUSEVENT_DEACTIVATED);

        setFocused(false);
    }

    @Override
    public void requestRedraw() {
        HudFrames current = frames;
        EmbeddedSceneInterface peer = getSceneInterface();
        if (current != null && peer != null) current.capture(peer);
    }

    @Override
    public void setScene(final Scene newScene, final Group rootNode) {
        this.rootNode = rootNode;
        this.rootNode.getStyleClass().add("root");
        JfxPlatform.runInFxThread(() -> setSceneImpl(newScene));
    }

    /**
     * Set a new scene to javaFX container.
     *
     * @param newScene the new scene.
     */
    private void setSceneImpl(final Scene newScene) {

        if (embeddedWindow != null && newScene == null) {
            embeddedWindow.hide();
            embeddedWindow = null;
        }

        // final Application application = notNull(getApplication());
        final Application application = getApplication();
        application.enqueue(() -> {
            picture.setCullHint(newScene == null ? CullHint.Always : CullHint.Never);
            return null;
        });

        this.scene = newScene;

        if (embeddedWindow == null && newScene != null) {
            embeddedWindow = new EmbeddedWindow(hostInterface);
        }

        if (embeddedWindow == null) {
            return;
        }

        embeddedWindow.setScene(newScene);

        if (!embeddedWindow.isShowing()) {
            embeddedWindow.show();
        }
    }

    @Override
    public void requestShowingCursor(final CursorFrame cursorFrame) {
        cursorProvider.show(cursorFrame);
    }

    @Override
    public Void writeToJme() {
        HudFrames current = frames;
        if (current != null) current.present();
        return null;
    }

    @Override
    public void requestEnabled(final boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * @return true if the javaFx is enabled.
     */
    public boolean isEnabled() {
        return enabled;
    }
}
