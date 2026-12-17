package org.xutil.aicli;

import com.intellij.openapi.actionSystem.*;
import com.intellij.terminal.frontend.view.*;
import org.junit.jupiter.api.*;
import org.w3c.dom.*;
import org.xutil.aicli.action.*;
import org.xutil.aicli.service.tools.*;
import org.xutil.aicli.settings.AiCliSettings.*;

import javax.xml.parsers.*;
import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies plugin descriptor XML files are well-formed, bind all expected popup menus, and match
 * action metadata defined in Java classes.
 */
class PluginDescriptorTest {

  /**
   * Verifies documentation and plugin descriptor stay aligned with registered tools and languages.
   *
   * @throws Exception if reading or parsing plugin descriptors fails
   */
  @Test
  void docsAndPluginDescriptorStayAlignedWithToolsAndLanguages() throws Exception {
    Document pluginXml = parseResource("/META-INF/plugin.xml");
    NodeList descriptions = pluginXml.getElementsByTagName("description");
    assertEquals(1, descriptions.getLength(), "Expected single <description> in plugin.xml");
    String pluginDescription = descriptions.item(0).getTextContent();
    String readme = Files.readString(resolveReadmePath(), StandardCharsets.UTF_8);

    for (String toolName : IdeToolSchemas.TOOL_NAMES) {
      assertTrue(pluginDescription.contains(toolName),
          "plugin.xml <description> is missing MCP tool: " + toolName);
      assertTrue(readme.contains(toolName),
          "README.md is missing MCP tool: " + toolName);
    }

    for (ResponseLanguage lang : ResponseLanguage.values()) {
      assertTrue(pluginDescription.contains(lang.displayName()),
          "plugin.xml <description> is missing ResponseLanguage: " + lang.displayName());
      assertTrue(readme.contains(lang.displayName()),
          "README.md is missing ResponseLanguage: " + lang.displayName());
    }

    for (String actionId : List.of(
        StartSessionAction.ACTION_ID,
        OpenCliBackendAction.ANTIGRAVITY_ACTION_ID,
        OpenCliBackendAction.COPILOT_ACTION_ID,
        AskAiCliAction.ACTION_ID,
        AskAiCliPresetAction.DOCUMENT_ACTION_ID,
        AskAiCliPresetAction.EXPLAIN_ACTION_ID,
        AskAiCliPresetAction.FIX_ACTION_ID,
        AskAiCliPresetAction.REVIEW_ACTION_ID,
        AskAiCliPresetAction.SIMPLIFY_ACTION_ID,
        AskAiCliPresetAction.TEST_ACTION_ID
    )) {
      assertNotNull(findElementById(pluginXml, "action", actionId),
          "Missing action id in plugin.xml: " + actionId);
    }
    assertNotNull(findElementById(pluginXml, "group", StartSessionSplitAction.TOOLBAR_GROUP_ID),
        "Missing toolbar split group in plugin.xml: " + StartSessionSplitAction.TOOLBAR_GROUP_ID);
  }

  /**
   * Verifies plugin metadata, extension classes, icons, and version resources are valid.
   *
   * @throws Exception if reading or parsing plugin descriptors fails
   */
  @Test
  void pluginMetadataExtensionClassesIconsAndVersionResourceAreValid() throws Exception {
    Document pluginXml = parseResource("/META-INF/plugin.xml");
    assertFalse(singleTagText(pluginXml, "id").isBlank());
    assertFalse(singleTagText(pluginXml, "name").isBlank());
    assertFalse(singleTagText(pluginXml, "version").isBlank());
    assertFalse(singleTagText(pluginXml, "change-notes").isBlank());

    NodeList ideaVersions = pluginXml.getElementsByTagName("idea-version");
    assertEquals(1, ideaVersions.getLength(), "Expected single <idea-version> in plugin.xml");
    Element ideaVersion = (Element) ideaVersions.item(0);
    assertEquals("263", ideaVersion.getAttribute("since-build"));
    assertEquals("263.*", ideaVersion.getAttribute("until-build"));

    for (String tag : List.of("applicationConfigurable", "postStartupActivity", "allowedActionsProvider")) {
      NodeList nodes = pluginXml.getElementsByTagName(tag);
      assertTrue(nodes.getLength() > 0, "Missing extension tag: " + tag);
      for (int i = 0; i < nodes.getLength(); i++) {
        Element el = (Element) nodes.item(i);
        for (String attr : List.of("instance", "implementation", "factoryClass")) {
          String className = el.getAttribute(attr);
          if (!className.isBlank()) {
            assertNotNull(Class.forName(className), "Extension class not found: " + className);
          }
        }
        String icon = el.getAttribute("icon");
        if (!icon.isBlank()) {
          assertNotNull(PluginDescriptorTest.class.getResource(icon), "Missing icon resource: " + icon);
        }
      }
    }
    assertEquals(0, pluginXml.getElementsByTagName("toolWindow").getLength(),
        "Unexpected <toolWindow> extension in plugin.xml");

    try (InputStream propsStream = PluginDescriptorTest.class.getResourceAsStream("/META-INF/ai-cli-assistant-version.properties")) {
      assertNotNull(propsStream, "Missing version properties resource");
      Properties props = new Properties();
      props.load(propsStream);
      String version = props.getProperty("version");
      assertNotNull(version);
      assertFalse(version.isBlank());
    }
  }

  /**
   * Verifies version numbers stay consistent across POM, descriptors, and README.
   *
   * @throws Exception if reading project files fails
   */
  @Test
  void versionNumbersStayAlignedAcrossPomDescriptorsAndReadme() throws Exception {
    Document pomXml = parseFile(resolveRepoFile("pom.xml"));
    String pomRevision = singleTagText(pomXml, "revision");
    assertFalse(pomRevision.isBlank(), "Expected non-blank <revision> in pom.xml");
    assertEquals(
        "${revision}",
        directChildText(pomXml.getDocumentElement(), "version"),
        "pom.xml <version> should reference ${revision}"
    );
    assertEquals(
        "AiCliAssistant_${project.version}",
        singleTagText(pomXml, "finalName"),
        "pom.xml <finalName> should use ${project.version}"
    );
    String pomReleaseVersion = stripSnapshotSuffix(pomRevision);

    // Source descriptors and assembly must stay parameterized via ${project.version}.
    Document sourcePluginXml = parseFile(resolveRepoFile("src/main/resources/META-INF/plugin.xml"));
    assertEquals("${project.version}", singleTagText(sourcePluginXml, "version"));
    assertTrue(singleTagText(sourcePluginXml, "change-notes").contains("<h3>${project.version}</h3>"));

    String versionPropsRaw = Files.readString(
        resolveRepoFile("src/main/resources/META-INF/ai-cli-assistant-version.properties"),
        StandardCharsets.UTF_8
    );
    assertTrue(versionPropsRaw.contains("version=${project.version}"));

    Document assemblyXml = parseFile(resolveRepoFile("src/assembly/plugin-zip.xml"));
    assertEquals("AiCliAssistant_${project.version}/lib", singleTagText(assemblyXml, "outputDirectory"));

    // Filtered classpath resources must match the active Maven build version when resource filtering ran.
    String filteredVersion = loadFilteredVersionProperty();
    String expectedReleaseVersion = pomReleaseVersion;
    if (!filteredVersion.contains("${")) {
      Document filteredPluginXml = parseResource("/META-INF/plugin.xml");
      assertEquals(filteredVersion, singleTagText(filteredPluginXml, "version"));
      assertTrue(
          singleTagText(filteredPluginXml, "change-notes").contains("<h3>" + filteredVersion + "</h3>"),
          "Filtered plugin.xml <change-notes> must contain heading for " + filteredVersion
      );
      if (!filteredVersion.endsWith("-SNAPSHOT")) {
        expectedReleaseVersion = filteredVersion;
      }
    }

    // updatePlugins.xml must match the release version across version, download URL, and change-notes.
    Document updatePluginsXml = parseFile(resolveRepoFile("updatePlugins.xml"));
    Element updatePluginEl = findElementById(updatePluginsXml, "plugin", singleTagText(sourcePluginXml, "id"));
    assertNotNull(updatePluginEl, "Missing <plugin> entry in updatePlugins.xml");
    assertEquals(expectedReleaseVersion, updatePluginEl.getAttribute("version"));
    assertEquals(
        "https://github.com/Neo-The-Wan/AiCliAssistant/releases/download/v"
            + expectedReleaseVersion + "/AiCliAssistant_" + expectedReleaseVersion + ".zip",
        updatePluginEl.getAttribute("url")
    );
    assertTrue(
        singleTagText(updatePluginsXml, "change-notes").contains("<h3>" + expectedReleaseVersion + "</h3>"),
        "updatePlugins.xml <change-notes> must contain heading for " + expectedReleaseVersion
    );

    // README build instructions must stay aligned with pom.xml's default revision and release version.
    String readme = Files.readString(resolveReadmePath(), StandardCharsets.UTF_8);
    assertTrue(
        readme.contains("(default " + pomRevision + ")"),
        "README.md should document default revision " + pomRevision
    );
    assertTrue(
        readme.contains("-Drevision=" + pomReleaseVersion),
        "README.md should document explicit release flag -Drevision=" + pomReleaseVersion
    );
  }

  /**
   * Verifies actions declared in plugin.xml match Java presentations and include Rider context.
   *
   * @throws Exception if parsing XML descriptors fails
   */
  @Test
  void pluginXmlActionsMatchJavaPresentationsAndIncludeRiderContext() throws Exception {
    Document pluginXml = parseResource("/META-INF/plugin.xml");
    Element askMenu = findElementById(pluginXml, "group", "org.xutil.aicli.AskAiCliMenu");
    assertNotNull(askMenu, "Missing AskAiCliMenu in plugin.xml");
    assertTrue(askMenu.getAttribute("description").contains("Solution Explorer"),
        "AskAiCliMenu description should mention Solution Explorer");

    Element toolbarGroup = findElementById(pluginXml, "group", StartSessionSplitAction.TOOLBAR_GROUP_ID);
    assertNotNull(toolbarGroup, "Missing StartSessionToolbarGroup in plugin.xml");
    assertEquals(StartSessionSplitAction.class.getName(), toolbarGroup.getAttribute("class"));
    AnAction splitInstance = (AnAction) Class.forName(toolbarGroup.getAttribute("class"))
        .getDeclaredConstructor().newInstance();
    assertEquals(toolbarGroup.getAttribute("text"), splitInstance.getTemplatePresentation().getText());
    assertEquals(toolbarGroup.getAttribute("description"), splitInstance.getTemplatePresentation().getDescription());

    NodeList actions = pluginXml.getElementsByTagName("action");
    assertEquals(10, actions.getLength(), "Expected 10 registered actions in plugin.xml");
    for (int i = 0; i < actions.getLength(); i++) {
      Element actionEl = (Element) actions.item(i);
      String id = actionEl.getAttribute("id");
      String className = actionEl.getAttribute("class");
      String xmlText = actionEl.getAttribute("text");
      String xmlDescription = actionEl.getAttribute("description");

      AnAction instance = (AnAction) Class.forName(className).getDeclaredConstructor().newInstance();
      Presentation template = instance.getTemplatePresentation();
      assertEquals(xmlText, template.getText(), "Text mismatch for action " + id);
      assertEquals(xmlDescription, template.getDescription(), "Description mismatch for action " + id);
      if (id.contains(".Ask")) {
        assertTrue(xmlDescription.contains("Solution Explorer"),
            "Ask action description should mention Solution Explorer: " + id);
      }
    }
  }

  /**
   * Verifies plugin.xml registers the ask menu in editor, project, and changes popups.
   *
   * @throws Exception if parsing XML descriptors fails
   */
  @Test
  void pluginXmlRegistersAskMenuInEditorProjectAndChangesPopups() throws Exception {
    Document pluginXml = parseResource("/META-INF/plugin.xml");
    Element popupGroup = findElementById(pluginXml, "group", "org.xutil.aicli.AskAiCliPopupGroup");
    assertNotNull(popupGroup, "Missing AskAiCliPopupGroup in plugin.xml");

    Map<String, String> anchors = new LinkedHashMap<>();
    NodeList children = popupGroup.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      if (children.item(i) instanceof Element el && "add-to-group".equals(el.getTagName())) {
        anchors.put(el.getAttribute("group-id"), el.getAttribute("anchor"));
      }
    }

    assertEquals(
        Map.of(
            "EditorPopupMenu", "last",
            "Diff.EditorPopupMenu", "last",
            "ProjectViewPopupMenu", "last",
            "ConsoleView.PopupMenu", "last",
            "TestTreePopupMenu", "last"
        ),
        anchors
    );
  }

  /**
   * Verifies the optional Rider descriptor registers the ask menu in Solution Explorer.
   *
   * @throws Exception if parsing XML descriptors fails
   */
  @Test
  void riderOptionalDescriptorRegistersAskMenuInSolutionExplorer() throws Exception {
    Document pluginXml = parseResource("/META-INF/plugin.xml");
    assertTrue(hasOptionalDependency(pluginXml, "com.intellij.modules.rider", "ai-cli-rider.xml"),
        "plugin.xml must declare optional com.intellij.modules.rider dependency with config-file=ai-cli-rider.xml");
    assertTrue(hasOptionalDependency(pluginXml, "com.intellij.modules.vcs", "ai-cli-vcs.xml"),
        "plugin.xml must declare optional com.intellij.modules.vcs dependency with config-file=ai-cli-vcs.xml");
    assertTrue(hasOptionalDependency(pluginXml, "Git4Idea", "ai-cli-git.xml"),
        "plugin.xml must declare optional Git4Idea dependency with config-file=ai-cli-git.xml");

    Document riderXml = parseResource("/META-INF/ai-cli-rider.xml");
    assertEquals(
        Map.of(
            "SolutionExplorerPopupMenu", "last",
            "Rider.UnitTesting.SessionPopup", "last"
        ),
        collectReferenceMenuBindings(riderXml)
    );

    Document vcsXml = parseResource("/META-INF/ai-cli-vcs.xml");
    assertEquals(0, vcsXml.getElementsByTagName("dependencies").getLength(),
        "ai-cli-vcs.xml must not declare <dependencies> inside an optional <depends config-file>");
    assertEquals(
        Map.of(
            "ChangesViewPopupMenu", "last",
            "Vcs.Log.ChangesBrowser.Popup", "last",
            "Vcs.Log.ContextMenu", "last"
        ),
        collectReferenceMenuBindings(vcsXml)
    );
    NodeList appServices = vcsXml.getElementsByTagName("applicationService");
    assertEquals(1, appServices.getLength(), "ai-cli-vcs.xml must register VcsPlatformBridge service");
    Element bridgeEl = (Element) appServices.item(0);
    assertEquals("org.xutil.aicli.vcs.VcsPlatformBridge", bridgeEl.getAttribute("serviceInterface"));
    assertEquals("org.xutil.aicli.vcs.VcsPlatformBridgeImpl", bridgeEl.getAttribute("serviceImplementation"));

    Document gitXml = parseResource("/META-INF/ai-cli-git.xml");
    assertEquals(
        Map.of("Git.Stage.Tree.Menu", "last"),
        collectReferenceMenuBindings(gitXml)
    );
  }

  /**
   * Verifies the terminal allowed-actions provider registers open-CLI actions.
   *
   * @throws Exception if parsing XML descriptors fails
   */
  @Test
  @SuppressWarnings("UnstableApiUsage")
  void terminalAllowedActionsProviderRegistersOpenCliActions() throws Exception {
    Document pluginXml = parseResource("/META-INF/plugin.xml");
    NodeList allowedNodes = pluginXml.getElementsByTagName("allowedActionsProvider");
    assertEquals(1, allowedNodes.getLength(), "Expected single <allowedActionsProvider> in plugin.xml");
    Element allowedEl = (Element) allowedNodes.item(0);
    Element extensionsParent = (Element) allowedEl.getParentNode();
    assertEquals("org.jetbrains.plugins.terminal", extensionsParent.getAttribute("defaultExtensionNs"));
    assertEquals(AiCliTerminalAllowedActionsProvider.class.getName(), allowedEl.getAttribute("implementation"));

    TerminalAllowedActionsProvider provider = (TerminalAllowedActionsProvider)
        Class.forName(allowedEl.getAttribute("implementation")).getDeclaredConstructor().newInstance();
    assertEquals(
        List.of(
            StartSessionAction.ACTION_ID,
            OpenCliBackendAction.ANTIGRAVITY_ACTION_ID,
            OpenCliBackendAction.COPILOT_ACTION_ID
        ),
        provider.getActionIds()
    );
  }

  private static String stripSnapshotSuffix(String version) {
    return version.endsWith("-SNAPSHOT")
        ? version.substring(0, version.length() - "-SNAPSHOT".length())
        : version;
  }

  private static String loadFilteredVersionProperty() throws IOException {
    try (InputStream propsStream = PluginDescriptorTest.class.getResourceAsStream("/META-INF/ai-cli-assistant-version.properties")) {
      assertNotNull(propsStream, "Missing version properties resource");
      Properties props = new Properties();
      props.load(propsStream);
      String version = props.getProperty("version");
      assertNotNull(version);
      assertFalse(version.isBlank());
      return version.trim();
    }
  }

  private static String singleTagText(Document doc, String tagName) {
    NodeList nodes = doc.getElementsByTagName(tagName);
    assertEquals(1, nodes.getLength(), "Expected single <" + tagName + ">");
    return nodes.item(0).getTextContent().trim();
  }

  private static String directChildText(Element parent, String tagName) {
    NodeList children = parent.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      if (children.item(i) instanceof Element el && tagName.equals(el.getTagName())) {
        return el.getTextContent().trim();
      }
    }
    fail("Missing direct child <" + tagName + "> under <" + parent.getTagName() + ">");
    return "";
  }

  private static Path resolveReadmePath() {
    return resolveRepoFile("README.md");
  }

  private static Path resolveRepoFile(String relativePath) {
    Path direct = Path.of(relativePath);
    if (Files.isRegularFile(direct)) {
      return direct;
    }
    Path nested = Path.of("AiCliAssistant").resolve(relativePath);
    assertTrue(Files.isRegularFile(nested), "Could not locate " + relativePath + " from " + Path.of("").toAbsolutePath());
    return nested;
  }

  private static Document parseFile(Path path) throws Exception {
    try (InputStream in = Files.newInputStream(path)) {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      return factory.newDocumentBuilder().parse(in);
    }
  }

  private static Document parseResource(String resourcePath) throws Exception {
    try (InputStream in = PluginDescriptorTest.class.getResourceAsStream(resourcePath)) {
      assertNotNull(in, "Missing resource on classpath: " + resourcePath);
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      return factory.newDocumentBuilder().parse(in);
    }
  }

  private static Element findElementById(Document doc, String tagName, String id) {
    NodeList nodes = doc.getElementsByTagName(tagName);
    for (int i = 0; i < nodes.getLength(); i++) {
      Element el = (Element) nodes.item(i);
      if (id.equals(el.getAttribute("id"))) {
        return el;
      }
    }
    return null;
  }

  private static boolean hasOptionalDependency(Document doc, String moduleId, String configFile) {
    NodeList nodes = doc.getElementsByTagName("depends");
    for (int i = 0; i < nodes.getLength(); i++) {
      Element el = (Element) nodes.item(i);
      if (moduleId.equals(el.getTextContent().trim())
          && "true".equals(el.getAttribute("optional"))
          && configFile.equals(el.getAttribute("config-file"))) {
        return true;
      }
    }
    return false;
  }

  private static Map<String, String> collectReferenceMenuBindings(Document doc) {
    Map<String, String> bindings = new LinkedHashMap<>();
    NodeList refs = doc.getElementsByTagName("reference");
    for (int i = 0; i < refs.getLength(); i++) {
      Element ref = (Element) refs.item(i);
      if (!"org.xutil.aicli.AskAiCliPopupGroup".equals(ref.getAttribute("ref"))) {
        continue;
      }
      NodeList addToGroups = ref.getElementsByTagName("add-to-group");
      for (int j = 0; j < addToGroups.getLength(); j++) {
        Element group = (Element) addToGroups.item(j);
        bindings.put(group.getAttribute("group-id"), group.getAttribute("anchor"));
      }
    }
    return bindings;
  }
}
