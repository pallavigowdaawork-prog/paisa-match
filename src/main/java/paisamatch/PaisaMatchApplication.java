package paisamatch;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import paisamatch.Rows.Rates;

@SpringBootApplication
public class PaisaMatchApplication {
    public static void main(String[] args) {
        SpringApplication.run(PaisaMatchApplication.class, args);
    }

    @Bean
    Rates rates(@Value("${paisa.fee-basis-points}") int feeBasisPoints, @Value("${paisa.gst-percent}") int gstPercent) {
        return new Rates(feeBasisPoints, gstPercent);
    }
}
