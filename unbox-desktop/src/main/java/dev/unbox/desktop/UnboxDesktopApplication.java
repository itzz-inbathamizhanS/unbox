package dev.unbox.desktop;

import dev.unbox.desktop.service.UnboxJobService;
import dev.unbox.desktop.theme.UnboxTheme;
import dev.unbox.desktop.views.MainFrame;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import javax.swing.SwingUtilities;

/**
 * Standalone Unbox Desktop Application (runs independently with embedded Spring Boot queue & Swing/FlatLaf UI).
 */
@SpringBootApplication
public class UnboxDesktopApplication {

    public static void main(String[] args) {
        UnboxTheme.apply(false);

        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(UnboxDesktopApplication.class)
                .headless(false)
                .web(WebApplicationType.NONE)
                .run(args);

        UnboxJobService jobService = ctx.getBean(UnboxJobService.class);
        SwingUtilities.invokeLater(() -> {
            MainFrame frame = new MainFrame(jobService);
            frame.setVisible(true);
        });
    }
}
