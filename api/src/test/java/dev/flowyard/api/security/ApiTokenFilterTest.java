package dev.flowyard.api.security;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Rejected requests are logged, aggregated so a flood cannot flood the log, and never with the presented token. */
class ApiTokenFilterTest {

    private static final String TOKEN = "unit-test-operator-token-0123456789";
    private static final String PRESENTED = "presented-secret-guess-0123456789abc";

    private final Logger filterLog = (Logger) LoggerFactory.getLogger(ApiTokenFilter.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void capture() {
        appender.start();
        filterLog.addAppender(appender);
    }

    @AfterEach
    void release() {
        filterLog.detachAppender(appender);
    }

    private static int reject(ApiTokenFilter filter, String path) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setRemoteAddr("192.0.2.7");
        request.addHeader("Authorization", "Bearer " + PRESENTED);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    private List<String> warnings() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void floodOfRejectionsIsLoggedOnceWithoutTheToken() throws Exception {
        // The ticket store is never asked: every request here carries a (wrong) bearer token and no ticket.
        ApiTokenFilter filter = new ApiTokenFilter(TOKEN, new EventTickets(TOKEN, Duration.ofSeconds(30), null),
                new ObjectMapper());

        for (int i = 0; i < 1_000; i++) {
            assertThat(reject(filter, "/runs/" + i)).isEqualTo(401);
        }

        assertThat(warnings()).hasSize(1);
        assertThat(warnings().getFirst()).contains("GET /runs/0", "192.0.2.7").doesNotContain(PRESENTED, TOKEN);
    }

    /** A ticket store whose database is down: every statement fails. */
    private static JdbcOperations failingDatabase(int[] calls) {
        return (JdbcOperations) java.lang.reflect.Proxy.newProxyInstance(ApiTokenFilterTest.class.getClassLoader(),
                new Class<?>[] {JdbcOperations.class}, (proxy, method, args) -> {
                    calls[0]++;
                    throw new DataAccessResourceFailureException("connection refused");
                });
    }

    private static MockHttpServletResponse stream(ApiTokenFilter filter, String ticket) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/events");
        request.setParameter("ticket", ticket);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    @Test
    void aTicketThatCannotBeCheckedIsUnavailableAndAForgedOneNeverAsksTheDatabase() throws Exception {
        int[] calls = {0};
        EventTickets tickets = new EventTickets(TOKEN, Duration.ofSeconds(30), failingDatabase(calls));
        ApiTokenFilter filter = new ApiTokenFilter(TOKEN, tickets, new ObjectMapper());

        // A well-formed ticket with a valid MAC for this token needs the database.
        String valid = tickets.mint();
        MockHttpServletResponse unavailable = stream(filter, valid);
        assertThat(unavailable.getStatus()).isEqualTo(503);
        assertThat(unavailable.getContentAsString()).contains("urn:flowyard:problem:unavailable");
        assertThat(calls[0]).isEqualTo(1);

        String forged = valid.substring(0, 30) + (valid.charAt(30) == 'A' ? 'B' : 'A') + valid.substring(31);
        String nonCanonical = valid.substring(0, 42) + (char) (valid.charAt(42) + 1);
        assertThat(stream(filter, nonCanonical).getStatus()).isEqualTo(401);
        MockHttpServletResponse forgedResponse = stream(filter, forged);
        assertThat(forgedResponse.getStatus()).isEqualTo(401);
        assertThat(calls[0]).as("forged and non-canonical tickets cost no statement").isEqualTo(1);
    }
}
