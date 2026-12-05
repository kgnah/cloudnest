package io.github.kgnah.cloudnest.controller;

import io.github.kgnah.cloudnest.dto.GithubWebhookPayload;
import io.github.kgnah.cloudnest.entity.Deployment;
import io.github.kgnah.cloudnest.service.DeploymentService;
import io.github.kgnah.cloudnest.service.GithubWebhookSignatureService;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/webhooks")
public class WebhookController {

    private final DeploymentService deploymentService;
    private final GithubWebhookSignatureService signatureService;
    private final ObjectMapper objectMapper;

    public WebhookController(DeploymentService deploymentService, GithubWebhookSignatureService signatureService, ObjectMapper objectMapper) {

        this.deploymentService = deploymentService;
        this.signatureService = signatureService;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/github")
    public ResponseEntity<String> handleGithubWebhook(
            @RequestBody String rawpayload,
            @RequestHeader(value = "X-Hub-Signature-256", required = false)
            String signature,
            @RequestHeader(value = "X-Github-Event", required = false)
            String event) {

        // 1. verify the webhook signature
        if (!signatureService.isValidSignature(rawpayload, signature)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid webhook signature");
        }

        // 2. only process push events
        if (!"push".equals(event)) {
            return ResponseEntity.ok("Ignored event: " + event);
        }

        // 3. parse the json payload
        GithubWebhookPayload payload;

        try {
            payload = objectMapper.readValue(rawpayload, GithubWebhookPayload.class);
        }
        catch (Exception e) {
            System.err.println("Failed to parse Github webhook payload: " + e.getMessage());

            return ResponseEntity.badRequest().body("Invalid webhook JSON payload.");
        }

        // validate branch reference
        if (payload == null || payload.getRef() == null || payload.getRef().isBlank()) {
            return ResponseEntity.badRequest().body("Invalid webhook payload: branch reference is missing.");
        }

        // 4. only deploy from main
        if (!"refs/heads/main".equals(payload.getRef())) {
            return ResponseEntity.ok("Ignored push to branch: " + payload.getRef());
        }

        if (payload.getRepository() == null || payload.getRepository().getClone_url() == null || payload.getRepository().getClone_url().isBlank()) {
            return ResponseEntity.badRequest().body("Invalid webhook payload: repository URL is missing.");
        }

        // remove trailing .git from the webhook url
        String repositoryUrl = payload.getRepository().getClone_url().trim();

        if (repositoryUrl.endsWith(".git")) {
            repositoryUrl = repositoryUrl.substring(0, repositoryUrl.length() - 4);
        }

        // 5. find the matching deployment
        List <Deployment> deployments = deploymentService.findAllByRepositoryUrl(
                repositoryUrl);

        if (deployments.isEmpty()) {
            System.out.println("No matching deployments found for repository: " + repositoryUrl);

            return ResponseEntity.ok("Webhook received, but no deployments are connected to this repository.");
        }

        System.out.println("Received GitHub webhook!");
        System.out.println("Branch: " + payload.getRef());
        System.out.println("Repository: " + repositoryUrl);

        int successCount = 0;
        int failureCount = 0;

        for (Deployment deployment : deployments) {

            System.out.println("Matched deployment: " + deployment.getName());
            System.out.println("Deployment ID: " + deployment.getId());


            try {
                // 6. rebuild the Docker image from the latest repository code
                String newImage = deploymentService.rebuildDeploymentImage(deployment);

                // 7. replace the old container with a new one
                deploymentService.redeployContainer(deployment, newImage);

                successCount++;
                System.out.println("Successfully redeployed: " + deployment.getName());
            }
            catch (Exception e) {

                failureCount++;
                System.err.println("Failed to redeploy: " + deployment.getName());

                e.printStackTrace();
            }
        }

        return ResponseEntity.ok("Webhook processed. Successful deployments: " + successCount + ", Failed deployments: " + failureCount);
    }
}
