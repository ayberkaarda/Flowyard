package dev.flowyard.api.security;

import dev.flowyard.api.security.EventTickets.Ticket;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code POST /events/tickets}: a single-use ticket for one {@code GET /events?ticket=} connection. */
@RestController
class TicketController {

    private final EventTickets tickets;

    TicketController(EventTickets tickets) {
        this.tickets = tickets;
    }

    @PostMapping("/events/tickets")
    @ResponseStatus(HttpStatus.CREATED)
    Ticket issue() {
        return tickets.issue();
    }
}
