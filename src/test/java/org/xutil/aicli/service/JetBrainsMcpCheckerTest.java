package org.xutil.aicli.service;

import org.junit.jupiter.api.*;
import org.xutil.aicli.service.JetBrainsMcpChecker.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link JetBrainsMcpChecker}.
 */
class JetBrainsMcpCheckerTest {

  @SuppressWarnings("unused")
  private static final class StubService {
    private final Object running;
    private final Object port;
    private final Object streamUrl;
    private final Object portFlow;
    private final boolean throwOnIsRunning;

    StubService(Object running, Object port, Object streamUrl, Object portFlow, boolean throwOnIsRunning) {
      this.running = running;
      this.port = port;
      this.streamUrl = streamUrl;
      this.portFlow = portFlow;
      this.throwOnIsRunning = throwOnIsRunning;
    }

    public Object isRunning() {
      if (throwOnIsRunning) {
        throw new IllegalStateException("boom");
      }
      return running;
    }

    public Object getPort() {
      return port;
    }

    public Object getServerStreamUrl() {
      return streamUrl;
    }

    public Object getServerPortFlow() {
      return portFlow;
    }
  }

  /**
   * Verifies reflective inspection across null, missing-method, stopped, running, and throwing service stubs.
   */
  @Test
  void inspectServiceDetailsHandlesAllServiceShapes() {
    assertEquals(Status.UNKNOWN, JetBrainsMcpChecker.inspectService(null));
    assertEquals(Status.UNKNOWN, JetBrainsMcpChecker.inspectService(new Object()));

    Object flowSentinel = new Object();

    ServerSnapshot nonBoolean = JetBrainsMcpChecker.inspectServiceDetails(
        new StubService("yes", 64000, null, flowSentinel, false)
    );
    assertEquals(Status.UNKNOWN, nonBoolean.status());
    assertSame(flowSentinel, nonBoolean.serverPortFlow());

    ServerSnapshot stopped = JetBrainsMcpChecker.inspectServiceDetails(
        new StubService(false, 64000, null, flowSentinel, false)
    );
    assertEquals(Status.SERVER_STOPPED, stopped.status());
    assertNull(stopped.port());
    assertNull(stopped.streamUrl());
    assertSame(flowSentinel, stopped.serverPortFlow());

    ServerSnapshot runningPortOnly = JetBrainsMcpChecker.inspectServiceDetails(
        new StubService(true, 64342, " ", flowSentinel, false)
    );
    assertEquals(Status.RUNNING, runningPortOnly.status());
    assertEquals(64342, runningPortOnly.port());
    assertEquals("http://127.0.0.1:64342/stream", runningPortOnly.streamUrl());

    ServerSnapshot runningExplicitUrl = JetBrainsMcpChecker.inspectServiceDetails(
        new StubService(true, -1, " http://127.0.0.1:12345/stream ", null, false)
    );
    assertEquals(Status.RUNNING, runningExplicitUrl.status());
    assertNull(runningExplicitUrl.port());
    assertEquals("http://127.0.0.1:12345/stream", runningExplicitUrl.streamUrl());

    ServerSnapshot throwing = JetBrainsMcpChecker.inspectServiceDetails(
        new StubService(true, 64000, null, flowSentinel, true)
    );
    assertEquals(Status.UNKNOWN, throwing.status());
    assertSame(flowSentinel, throwing.serverPortFlow());

    ServerSnapshot invalidPortAndUrl = JetBrainsMcpChecker.inspectServiceDetails(
        new StubService(true, 70000, "javascript:alert(1)", null, false)
    );
    assertEquals(Status.RUNNING, invalidPortAndUrl.status());
    assertNull(invalidPortAndUrl.port());
    assertNull(invalidPortAndUrl.streamUrl());
  }

  /**
   * Verifies {@link JetBrainsMcpChecker#buildStreamUrl(int)} and {@link ServerSnapshot#effectiveStreamUrl()}.
   */
  @Test
  void snapshotIsRunningAndEffectiveStreamUrl() {
    assertEquals("http://127.0.0.1:64342/stream", JetBrainsMcpChecker.buildStreamUrl(64342));

    ServerSnapshot explicit = new ServerSnapshot(Status.RUNNING, 64342, "http://127.0.0.1:9999/mcp", null);
    assertTrue(explicit.isRunning());
    assertEquals("http://127.0.0.1:9999/mcp", explicit.effectiveStreamUrl());

    ServerSnapshot portFallback = new ServerSnapshot(Status.RUNNING, 64342, "   ", null);
    assertEquals("http://127.0.0.1:64342/stream", portFallback.effectiveStreamUrl());

    ServerSnapshot invalid = new ServerSnapshot(Status.SERVER_STOPPED, 0, null, null);
    assertFalse(invalid.isRunning());
    assertNull(invalid.effectiveStreamUrl());
  }

  @SuppressWarnings("unused")
  private static final class PartialService {
    public boolean isRunning() {
      return true;
    }

    public int getPort() {
      return 64342;
    }
  }

  /**
   * Verifies {@link JetBrainsMcpChecker#inspectServiceDiagnostics(Object, boolean, boolean)}
   * across null, full, and partial reflective service shapes.
   */
  @Test
  void inspectServiceDiagnosticsReportsMethodAvailability() {
    ReflectionDiagnostics missingInstance = JetBrainsMcpChecker.inspectServiceDiagnostics(null, true, true);
    assertEquals(Status.UNKNOWN, missingInstance.status());
    assertTrue(missingInstance.pluginLoaded());
    assertTrue(missingInstance.serviceClassResolved());
    assertFalse(missingInstance.serviceLookupFailed());
    assertFalse(missingInstance.serviceInstancePresent());
    assertFalse(missingInstance.isRunningMethodResolved());

    ReflectionDiagnostics full = JetBrainsMcpChecker.inspectServiceDiagnostics(
        new StubService(true, 64342, null, new Object(), false),
        true,
        true
    );
    assertEquals(Status.RUNNING, full.status());
    assertTrue(full.serviceInstancePresent());
    assertTrue(full.isRunningMethodResolved());
    assertTrue(full.portMethodResolved());
    assertTrue(full.streamUrlMethodResolved());
    assertTrue(full.portFlowMethodResolved());
    assertEquals(64342, full.port());

    ReflectionDiagnostics partial = JetBrainsMcpChecker.inspectServiceDiagnostics(
        new PartialService(),
        true,
        true
    );
    assertEquals(Status.RUNNING, partial.status());
    assertTrue(partial.isRunningMethodResolved());
    assertTrue(partial.portMethodResolved());
    assertFalse(partial.streamUrlMethodResolved());
    assertFalse(partial.portFlowMethodResolved());

    ReflectionDiagnostics inheritedFromPackagePrivate = JetBrainsMcpChecker.inspectServiceDiagnostics(
        new PublicDerivedService(),
        true,
        true
    );
    assertEquals(Status.RUNNING, inheritedFromPackagePrivate.status());
    assertTrue(inheritedFromPackagePrivate.isRunningMethodResolved());
    assertTrue(inheritedFromPackagePrivate.portMethodResolved());
    assertEquals(64342, inheritedFromPackagePrivate.port());

    ReflectionDiagnostics inheritedFromPackagePrivateInterface = JetBrainsMcpChecker.inspectServiceDiagnostics(
        new PublicInterfaceImpl(),
        true,
        true
    );
    assertEquals(Status.RUNNING, inheritedFromPackagePrivateInterface.status());
    assertTrue(inheritedFromPackagePrivateInterface.isRunningMethodResolved());
    assertTrue(inheritedFromPackagePrivateInterface.portMethodResolved());
    assertEquals(64342, inheritedFromPackagePrivateInterface.port());
  }

  private static class PackagePrivateBaseService {
    /**
     * Reports whether the mock service is running.
     *
     * @return always {@code true}
     */
    public boolean isRunning() {
      return true;
    }

    /**
     * Returns the mock service listening port.
     *
     * @return fixed test port {@code 64342}
     */
    public int getPort() {
      return 64342;
    }
  }

  /**
   * Public service fixture extending a package-private base class for reflection tests.
   */
  public static final class PublicDerivedService extends PackagePrivateBaseService {
    /**
     * Creates the derived test service fixture.
     */
    public PublicDerivedService() {
    }
  }

  private interface PackagePrivateServiceInterface {
    /**
     * Reports whether the mock service is running.
     *
     * @return {@code true} when running
     */
    boolean isRunning();

    /**
     * Returns the mock service listening port.
     *
     * @return listening port
     */
    int getPort();
  }

  /**
   * Public service interface fixture extending a package-private interface for reflection tests.
   */
  public interface PublicServiceSubInterface extends PackagePrivateServiceInterface {
  }

  private static final class PublicInterfaceImpl implements PublicServiceSubInterface {
    @Override
    public boolean isRunning() {
      return true;
    }

    @Override
    public int getPort() {
      return 64342;
    }
  }
}
