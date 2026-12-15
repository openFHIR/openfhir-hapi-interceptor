package com.syntaric.openehr;

import com.syntaric.InterceptorProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OpenEhrCdrFileLoaderTest {

    @TempDir
    Path dir;

    @Test
    void fieldsTheInterceptorDoesNotKnowAreIgnored() throws Exception {
        // a registry shared with other tools carries keys of theirs, such as endpointType
        final Path file = dir.resolve("cdrs.yml");
        Files.writeString(file, """
                - id: local
                  name: EHRbase (local)
                  endpointType: openehr
                  baseUrl: http://ehrbase:8080/ehrbase/rest
                  authMethod: basic
                  basicAuth:
                    username: ehrbase-user
                    password: secret
                    realm: ignored-too
                """);

        final List<OpenEhrCdrFileLoader.CdrEntry> entries = loader(file).load();

        assertEquals(1, entries.size());
        assertEquals("local", entries.get(0).getId());
        assertEquals(OpenEhrCdrFileLoader.AuthMethod.BASIC, entries.get(0).getAuthMethod());
        assertEquals("ehrbase-user", entries.get(0).getBasicAuth().getUsername());
    }

    private static OpenEhrCdrFileLoader loader(final Path file) {
        final InterceptorProperties properties = new InterceptorProperties();
        properties.setCdrsConfigFile(file.toString());
        return new OpenEhrCdrFileLoader(properties);
    }
}
