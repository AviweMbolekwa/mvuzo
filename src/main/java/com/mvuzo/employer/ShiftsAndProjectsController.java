package com.mvuzo.employer;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.work.OpenShiftService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/employer")
public class ShiftsAndProjectsController {

    public record NewOpenShift(@NotNull UUID siteId, @NotNull Instant startsAt, @NotNull Instant endsAt,
                               @DecimalMin("0") BigDecimal bonus, String note) {}

    public record NewProject(@NotBlank String name, @NotNull @DecimalMin("1") BigDecimal budget) {}

    public record NewMilestone(@NotBlank String name, @NotNull @DecimalMin("1") BigDecimal amount,
                               @NotEmpty List<UUID> workerIds) {}

    private final OpenShiftService openShifts;
    private final ProjectService projects;

    public ShiftsAndProjectsController(OpenShiftService openShifts, ProjectService projects) {
        this.openShifts = openShifts;
        this.projects = projects;
    }

    @GetMapping("/open-shifts")
    List<OpenShiftService.OpenShift> openShifts(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        return openShifts.forEmployer(employerId);
    }

    @PostMapping("/open-shifts")
    @ResponseStatus(HttpStatus.CREATED)
    OpenShiftService.Posted postShift(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                      @Valid @RequestBody NewOpenShift req) {
        return openShifts.post(employerId, req.siteId(), req.startsAt(), req.endsAt(), req.bonus(), req.note());
    }

    @PostMapping("/open-shifts/{id}/cancel")
    OpenShiftService.OpenShift cancelShift(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                           @PathVariable UUID id) {
        return openShifts.cancel(employerId, id);
    }

    @GetMapping("/projects")
    List<ProjectService.ProjectView> projects(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        return projects.list(employerId);
    }

    @PostMapping("/projects")
    @ResponseStatus(HttpStatus.CREATED)
    ProjectService.ProjectView createProject(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                             @Valid @RequestBody NewProject req) {
        return projects.create(employerId, req.name().trim(), req.budget());
    }

    @PostMapping("/projects/{id}/milestones")
    ProjectService.ProjectView addMilestone(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                            @PathVariable UUID id, @Valid @RequestBody NewMilestone req) {
        return projects.addMilestone(employerId, id, req.name().trim(), req.amount(), req.workerIds());
    }

    @PostMapping("/projects/{id}/milestones/{milestoneId}/verify")
    ProjectService.ProjectView verify(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                      @PathVariable UUID id, @PathVariable UUID milestoneId) {
        return projects.verify(employerId, id, milestoneId);
    }

    @PostMapping("/projects/{id}/milestones/{milestoneId}/cancel")
    ProjectService.ProjectView cancelMilestone(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId,
                                               @PathVariable UUID id, @PathVariable UUID milestoneId) {
        return projects.cancelMilestone(employerId, id, milestoneId);
    }

    @PostMapping("/projects/{id}/close")
    ProjectService.ProjectView close(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable UUID id) {
        return projects.close(employerId, id);
    }
}
