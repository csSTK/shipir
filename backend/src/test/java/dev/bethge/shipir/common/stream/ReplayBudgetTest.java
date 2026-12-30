package dev.bethge.shipir.common.stream;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class ReplayBudgetTest {

    @Test
    void countsEveryCharacterAsTheBytesItsJsonStringTakes() {
        var mapper = JsonMapper.builder().build();
        var all = new StringBuilder("/\"\\\b\t\n\f\r\u007f\u00e4\u20ac\ud83d\ude00\u2028");
        for (char c = 0; c < 0x80; c++) {
            all.append(c);
        }
        String text = all.toString();

        int written = mapper.writeValueAsString(text).getBytes(StandardCharsets.UTF_8).length - 2; // the quotes

        assertThat(ReplayBudget.escapedBytes(text)).isEqualTo(written);
        assertThat(ReplayBudget.escapedBytes(null)).isZero();
    }

    @Test
    void aBufferDropsItsOldestItemsAboveTheLineOrByteLimit() {
        var buffer = new ReplayBudget.Buffer<String>(3, 100);
        buffer.add("a", 40);
        buffer.add("b", 40);
        buffer.add("c", 40);
        assertThat(buffer).containsExactly("b", "c");
        buffer.add("d", 10);
        buffer.add("e", 10);
        assertThat(buffer).containsExactly("c", "d", "e");
        assertThat(buffer.dropped()).isEqualTo(2);
    }

    @Test
    void aBufferKeepsTheNewestItemEvenIfItAloneExceedsTheBytes() {
        var buffer = new ReplayBudget.Buffer<String>(3, 100);
        buffer.add("a", 10);
        buffer.add("huge", 500);
        assertThat(buffer).containsExactly("huge");
    }

    @Test
    void anAllowanceIsUsedUpAndComesBackAfterItsWindow() {
        var allowance = new ReplayBudget.Allowance(1000);
        assertThat(allowance.take(ReplayBudget.BYTES - 10, 0)).isTrue();
        assertThat(allowance.take(11, 999)).isFalse();
        assertThat(allowance.take(10, 999)).isTrue();
        assertThat(allowance.take(11, 1000)).isTrue();
    }
}
