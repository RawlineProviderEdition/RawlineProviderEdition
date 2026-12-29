package app.rawline.mobile.aidl;

import app.rawline.mobile.aidl.IChainStepCallback;
import app.rawline.mobile.aidl.IScanCallback;
import app.rawline.mobile.aidl.ISubscriptionCallback;
import app.rawline.mobile.aidl.ITestSessionCallback;
import app.rawline.mobile.bg.test.TestSpec;

interface ICoreService {
  // Test sessions: returns the session id, -1 while another session runs; stopTests stops the running one.
  int startTest(in TestSpec spec, ITestSessionCallback cb);
  void stopTests();
  int runningTestSession();
  // The services the check knows, as JSON {categories, checks}; "" when they cannot be read.
  String describeServiceChecks();
  boolean startChainStepTest(in long[] hops, long gid, IChainStepCallback cb);
  void stopChainStepTest();

  // Subscriptions (desktop GroupUpdater queue).
  void refreshGroup(long gid, boolean showDiff);
  void refreshAll(boolean onlyAllowed);
  long subscribeUrl(String url, String name, boolean autoUpdate, boolean allowInsecureRequests);
  void importUrl(String url, long gid);
  void importFile(String path, long gid);
  String groupAction(long gid, String action);
  // Resolve Domain for the given profiles, queued like groupAction; returns the report text.
  String resolveProfiles(in long[] ids);
  void registerSubscriptionCallback(ISubscriptionCallback cb);
  void unregisterSubscriptionCallback(ISubscriptionCallback cb);

  // WARP, through server serverId alone when > 0: blocks up to 10 s + 10 s per API host; returns JSON (see WarpRegistration).
  String warpRegister(String tunnelType, String proxy, in String[] apiHosts, boolean useCurrent,
      boolean tlsFragment, boolean tlsRecordFragment, String tlsFragmentFallbackDelay, long serverId, String registerId);
  // Ends the registration started under registerId, also when it has not started yet.
  oneway void stopWarpRegister(String registerId);
  // Opens a page through the unsaved WARP (its type and outbound JSON), behind server serverId when > 0; JSON (see WarpCheck).
  String checkWarp(String type, String json, long serverId, String checkId);
  // Ends the check started under checkId, also when it has not started yet.
  oneway void stopWarpCheck(String checkId);
  String testRoute(String requestJson);

  // AmneziaWG I1..I5 from a QUIC handshake to domain, built offline; returns JSON (see QuicSignature).
  String genQuicSignature(String domain);

  // CPU and heap profile of :bg: blocks for the window (at most 60 s) or until stopDiagnostics and writes the zip to
  // outputPath; returns "" or the error (see CoreDiagnostics).
  String captureDiagnostics(int durationMs, boolean contention, boolean trace, in String[] attachmentPaths, String outputPath);
  void stopDiagnostics();

  // IP scanner (desktop ScanManager, see ScanEngine). Saved resolver scans run under their id, WARP finder runs under
  // ids from -1 down. startScan blocks for the checks and returns {"error","targetsChanged"}; mode is StartMode.code.
  String startScan(long scanId, int mode);
  // The stored profile profileId, or with draftType set an editor's unsaved outbound (draftJson) in group gid;
  // nodeFilter is the node filter's text (see NodeFilter). Returns {"id","error"}, id < 0 on success.
  String startWarpFinder(long profileId, String draftType, String draftJson, long gid, String nodeFilter);
  // A running finder's node filter, from its next check on.
  void setWarpFinderNodeFilter(long id, String nodeFilter);
  // Pauses a saved scan or stops a finder run; the run reports through onState when it has stopped.
  void pauseScan(long id);
  // persist false (a backup restore): no run writes to the database any more.
  void stopAllScans(boolean persist);
  void forgetWarpFinder(long id);
  // State JSON of one run (see ScanEngine.stateJson), "" when unknown; activeScans: a JSON array of every run's state.
  String scanState(long id);
  String activeScans();
  // "" or why not.
  String deleteScan(long scanId, boolean deleteResultList);
  long ensureScanResultList(long scanId);
  // A registered callback first gets the state of every run.
  void registerScanCallback(IScanCallback cb);
  void unregisterScanCallback(IScanCallback cb);
}
