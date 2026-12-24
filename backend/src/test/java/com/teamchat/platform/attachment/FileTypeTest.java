package com.teamchat.platform.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class FileTypeTest {

    private static byte[] latin1(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void recognisesEachAcceptedTypeByItsFirstBytes() {
        assertThat(FileType.detect(latin1("\u0089PNG\r\n\u001a\n...."))).contains(FileType.PNG);
        assertThat(FileType.detect(latin1("\u00ff\u00d8\u00ff\u00e0...."))).contains(FileType.JPEG);
        assertThat(FileType.detect(latin1("GIF87a......"))).contains(FileType.GIF);
        assertThat(FileType.detect(latin1("GIF89a......"))).contains(FileType.GIF);
        assertThat(FileType.detect(latin1("RIFF\u0001\u0002\u0003\u0004WEBP"))).contains(FileType.WEBP);
        assertThat(FileType.detect(latin1("%PDF-1.7...."))).contains(FileType.PDF);
    }

    @Test
    void refusesEverythingElse() {
        for (String start : new String[] {"", "GIF", "<html>......", "<svg xmlns=..", "RIFF\u0001\u0002\u0003\u0004WAVE",
                "PK\u0003\u0004........", "MZ..........", " %PDF-1.7...", "\u0089PNG\n\u001a\n....."}) {
            assertThat(FileType.detect(latin1(start))).as(start).isEmpty();
        }
    }

    @Test
    void fileNamesLosePathsAndInvisibleCharactersButKeepTheirExtension() {
        assertThat(AttachmentService.cleanName("C:\\Users\\asha\\plan.pdf")).isEqualTo("plan.pdf");
        assertThat(AttachmentService.cleanName("../../etc/passwd")).isEqualTo("passwd");
        assertThat(AttachmentService.cleanName("a\r\nSet-Cookie: x.png")).isEqualTo("aSet-Cookie: x.png");
        assertThat(AttachmentService.cleanName("photo\u202Egpj.exe")).isEqualTo("photogpj.exe");
        assertThat(AttachmentService.cleanName("योजना.pdf")).isEqualTo("योजना.pdf");
        assertThat(AttachmentService.cleanName("x".repeat(300) + ".png")).hasSize(200).endsWith(".png");
        assertThat(AttachmentService.cleanName("folder/")).isEqualTo("file");
        assertThat(AttachmentService.cleanName(null)).isEqualTo("file");
    }
}
