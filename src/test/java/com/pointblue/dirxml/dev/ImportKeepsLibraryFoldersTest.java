package com.pointblue.dirxml.dev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.pointblue.dirxml.dev.ascode.AsCodeReader;
import com.pointblue.dirxml.dev.model.DriverSet;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@code import-ldif} (and {@code import-project}) over an existing tree keep its folder for each other Library,
 * as the vault reads do: a source that gains a second container named {@code Library} doesn't rename the first
 * one's folder (docs/library-containers.md, "Aliases across re-imports").
 */
public class ImportKeepsLibraryFoldersTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String DS = "cn=Set,o=system";
    private static final String SERVICES = "cn=Library,o=services";
    private static final String OTHER = "cn=Library,o=other";
    private static final String RULE = "<policy><rule><description>%s</description><conditions/><actions/></rule></policy>";

    private static String entry(String dn, String objectClass, String... attrs) {
        StringBuilder b = new StringBuilder("dn: ").append(dn).append("\nobjectClass: ").append(objectClass).append('\n');
        for (int i = 0; i < attrs.length; i += 2) {
            b.append(attrs[i]).append(": ").append(attrs[i + 1]).append('\n');
        }
        return b.append('\n').toString();
    }

    /** The driver set, its own Library, SERVICES with P, AD linking P; {@code second} adds OTHER with Q, linked too. */
    private Path ldif(String name, boolean second) throws Exception {
        StringBuilder b = new StringBuilder("version: 1\n\n");
        b.append(entry(DS, "DirXML-DriverSet"));
        b.append(entry("cn=Library," + DS, "DirXML-Library"));
        b.append(entry(SERVICES, "DirXML-Library"));
        b.append(entry("cn=P," + SERVICES, "DirXML-Rule", "XmlData", String.format(RULE, "P")));
        if (second) {
            b.append(entry(OTHER, "DirXML-Library"));
            b.append(entry("cn=Q," + OTHER, "DirXML-Rule", "XmlData", String.format(RULE, "Q")));
        }
        b.append(entry("cn=AD," + DS, "DirXML-Driver",
            "DirXML-JavaModule", "com.example.Shim",
            "DirXML-Policies", "cn=P," + SERVICES + "#0#2"));
        if (second) {
            b.setLength(b.length() - 1);
            b.append("DirXML-Policies: cn=Q,").append(OTHER).append("#1#2\n\n");
        }
        Path f = tmp.getRoot().toPath().resolve(name);
        Files.writeString(f, b.toString(), StandardCharsets.UTF_8);
        return f;
    }

    @Test
    public void aSecondImportKeepsTheTreesFolders() throws Exception {
        Path tree = tmp.newFolder("tree").toPath();
        Cli.importLdif(new String[] {"import-ldif", ldif("one.ldif", false).toString(), tree.toString(), "--driver-set", DS});
        DriverSet first = AsCodeReader.read(tree);
        assertEquals(Map.of("Library", SERVICES), first.libraries);
        assertNotNull(first.resolve("libraries/Library/P"));

        // the same LDIF with a second container named Library: on its own it would be Library@services and Library@other
        Cli.importLdif(new String[] {"import-ldif", ldif("two.ldif", true).toString(), tree.toString(), "--driver-set", DS});
        DriverSet now = AsCodeReader.read(tree);
        assertEquals(SERVICES, now.libraries.get("Library"));
        assertEquals(2, now.libraries.size());
        String otherAlias = now.libraries.entrySet().stream().filter(e -> e.getValue().equals(OTHER)).findFirst().orElseThrow().getKey();
        assertFalse("a new container takes no folder the tree has", otherAlias.equalsIgnoreCase("Library"));
        assertNotNull(now.resolve("libraries/Library/P"));
        assertNotNull(now.resolve("libraries/" + otherAlias + "/Q"));
        assertFalse(Files.exists(tree.resolve("libraries/Library@services")));
        assertTrue(now.unresolvedLinks().toString(), now.unresolvedLinks().isEmpty());
    }

    @Test
    public void aNewTreeTakesTheSourcesAliases() throws Exception {
        Path tree = tmp.newFolder("fresh").toPath();
        Cli.importLdif(new String[] {"import-ldif", ldif("two.ldif", true).toString(), tree.toString(), "--driver-set", DS});
        assertEquals(Map.of("Library@services", SERVICES, "Library@other", OTHER), AsCodeReader.read(tree).libraries);
    }
}
