package spelunk.testing;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Synthetic Spring MVC + MyBatis pet shop (no real or company code) and helpers that drive the real
 * executable application: {@code java -jar build/libs/spelunk.jar ...}.
 */
public final class AppFixture {

    static final String PKG = "demo.pets";
    public static final String CONTROLLER = PKG + ".PetController";
    public static final String SERVICE = PKG + ".PetService";
    public static final String MAPPER = PKG + ".PetMapper";

    public record Run(int exit, String out, String err) {}

    private AppFixture() {}

    private static Path jar() {
        String jar = System.getProperty("spelunk.jar");
        assertTrue(jar != null && Files.isRegularFile(Path.of(jar)),
                "system property spelunk.jar must point at the built bootJar (run via `gradle test`): " + jar);
        return Path.of(jar);
    }

    private static String java() {
        String java = System.getProperty("spelunk.java");
        return java != null ? java : Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    public static List<String> command(String... args) {
        List<String> cmd = new ArrayList<>(List.of(java(), "-jar", jar().toString()));
        cmd.addAll(List.of(args));
        return cmd;
    }

    /** Runs the application to completion, capturing stdout and stderr separately. */
    private static Run run(Path workDir, Map<String, String> env, String... args) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command(args)).directory(workDir.toFile());
        pb.environment().putAll(env);
        Path out = Files.createTempFile(workDir, "out", ".txt");
        Path err = Files.createTempFile(workDir, "err", ".txt");
        pb.redirectOutput(out.toFile()).redirectError(err.toFile()).redirectInput(ProcessBuilder.Redirect.PIPE);
        Process p = pb.start();
        p.getOutputStream().close();
        if (!p.waitFor(120, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("spelunk " + String.join(" ", args) + " timed out");
        }
        return new Run(p.exitValue(), Files.readString(out, StandardCharsets.UTF_8), Files.readString(err, StandardCharsets.UTF_8));
    }

    public static Run run(Path workDir, String... args) throws IOException, InterruptedException {
        return run(workDir, Map.of(), args);
    }

    /**
     * GET /pets -> PetService#list() -> PetMapper#findAll() -> SELECT PET JOIN OWNER.
     * POST /pets/{id}/adopt -> PetService#adopt(int,java.lang.String) -> PetMapper#updateStatus + #insertAdoption.
     */
    public static Path writePetShop(Path root) throws IOException {
        java(root, "PetController", """
                import org.springframework.stereotype.Controller;
                import org.springframework.web.bind.annotation.*;

                @Controller
                @RequestMapping("/pets")
                public class PetController {
                  private final PetService petService;

                  public PetController(PetService petService) { this.petService = petService; }

                  @GetMapping
                  public String list() {
                    petService.list();
                    return "pets";
                  }

                  @PostMapping("/{id}/adopt")
                  public String adopt(@PathVariable("id") int id, @RequestParam("owner") String owner) {
                    petService.adopt(id, owner);
                    return "redirect:/pets";
                  }
                }
                """);
        java(root, "PetService", """
                import java.util.List;
                import org.springframework.stereotype.Service;

                @Service
                public class PetService {
                  private final PetMapper petMapper;

                  public PetService(PetMapper petMapper) { this.petMapper = petMapper; }

                  public List<Pet> list() { return petMapper.findAll(); }

                  public void adopt(int id, String owner) {
                    petMapper.updateStatus(id, "ADOPTED");
                    petMapper.insertAdoption(id, owner);
                  }
                }
                """);
        java(root, "PetMapper", """
                import java.util.List;
                import org.apache.ibatis.annotations.Param;

                public interface PetMapper {
                  List<Pet> findAll();
                  void updateStatus(@Param("id") int id, @Param("status") String status);
                  void insertAdoption(@Param("id") int id, @Param("owner") String owner);
                }
                """);
        java(root, "Pet", "public class Pet { }\n");
        write(root, "src/main/resources/demo/pets/PetMapper.xml", """
                <?xml version="1.0" encoding="UTF-8" ?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
                    "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="demo.pets.PetMapper">
                  <select id="findAll" resultType="demo.pets.Pet">
                    SELECT P.ID, P.NAME, O.NAME AS OWNER_NAME
                    FROM PET P LEFT JOIN OWNER O ON P.OWNER_ID = O.ID
                  </select>
                  <update id="updateStatus">
                    UPDATE PET SET STATUS = #{status} WHERE ID = #{id}
                  </update>
                  <insert id="insertAdoption">
                    INSERT INTO ADOPTION (PET_ID, OWNER) VALUES (#{id}, #{owner})
                  </insert>
                </mapper>
                """);
        return root;
    }

    private static void java(Path root, String simpleName, String body) throws IOException {
        write(root, "src/main/java/demo/pets/" + simpleName + ".java", "package " + PKG + ";\n\n" + body);
    }

    private static void write(Path root, String rel, String content) throws IOException {
        Path file = root.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
