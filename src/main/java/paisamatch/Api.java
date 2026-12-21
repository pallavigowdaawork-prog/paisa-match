package paisamatch;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;
import paisamatch.Runs.*;

@RestController
@RequestMapping("/api")
public class Api {
    private final Runs runs;
    private final Rows.Rates rates;

    Api(Runs runs, Rows.Rates rates) {
        this.runs = runs;
        this.rates = rates;
    }

    @PostMapping("/runs")
    ResponseEntity<RunView> upload(@RequestParam MultipartFile orders, @RequestParam MultipartFile gateway, @RequestParam MultipartFile bank) throws IOException {
        return reply(runs.load(orders.getBytes(), gateway.getBytes(), bank.getBytes(), "Uploaded files"));
    }

    @PostMapping("/runs/sample")
    ResponseEntity<RunView> sample() {
        return reply(runs.loadSample());
    }

    @GetMapping("/runs")
    List<RunSummary> list() {
        return runs.list();
    }

    @GetMapping("/runs/{id}")
    RunView get(@PathVariable long id) {
        return runs.get(id);
    }

    @PostMapping("/exceptions/{id}/resolve")
    ExceptionView resolve(@PathVariable long id, @RequestBody Map<String, String> body) {
        return runs.resolve(id, body.get("by"), body.get("note"));
    }

    @PostMapping("/exceptions/{id}/reopen")
    ExceptionView reopen(@PathVariable long id, @RequestBody Map<String, String> body) {
        return runs.reopen(id, body.get("by"));
    }

    @GetMapping(value = "/sample/{name}.csv", produces = "text/csv")
    String sampleFile(@PathVariable String name) {
        Generator.Files sample = Generator.generate(Generator.SAMPLE_SEED, rates);
        return switch (name) {
            case "orders" -> sample.orders();
            case "gateway" -> sample.gateway();
            case "bank" -> sample.bank();
            default -> throw new NoSuchElementException("sample files are orders, gateway and bank");
        };
    }

    private static ResponseEntity<RunView> reply(Loaded loaded) {
        return ResponseEntity.status(loaded.created() ? HttpStatus.CREATED : HttpStatus.OK).body(loaded.run());
    }

    @RestControllerAdvice
    static class Errors {
        @ExceptionHandler({CsvFiles.BadFile.class, MissingServletRequestPartException.class, MultipartException.class})
        ResponseEntity<Map<String, String>> badRequest(Exception e) { return error(HttpStatus.BAD_REQUEST, e.getMessage()); }

        @ExceptionHandler(MaxUploadSizeExceededException.class)
        ResponseEntity<Map<String, String>> tooBig(Exception e) { return error(HttpStatus.CONTENT_TOO_LARGE, "a file is too large: each file may be 10MB and the three together 30MB"); }

        @ExceptionHandler(NoSuchElementException.class)
        ResponseEntity<Map<String, String>> missing(Exception e) { return error(HttpStatus.NOT_FOUND, e.getMessage()); }

        @ExceptionHandler(ResponseStatusException.class)
        ResponseEntity<Map<String, String>> status(ResponseStatusException e) { return error(HttpStatus.valueOf(e.getStatusCode().value()), e.getReason()); }

        /** The engine throws this when money does not balance; say so instead of hiding it. */
        @ExceptionHandler(IllegalStateException.class)
        ResponseEntity<Map<String, String>> broken(Exception e) {
            LoggerFactory.getLogger(Api.class).error("reconciliation refused: {}", e.getMessage());
            return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }

        private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
            return ResponseEntity.status(status).body(Map.of("error", message));
        }
    }
}
