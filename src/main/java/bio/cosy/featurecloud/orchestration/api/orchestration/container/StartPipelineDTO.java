package bio.cosy.featurecloud.orchestration.api.orchestration.container;

import bio.cosy.featurecloud.orchestration.base.BaseStartDTO;
import bio.cosy.featurecloud.orchestration.helper.ContainerNames;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import lombok.EqualsAndHashCode;

@EqualsAndHashCode(callSuper = true)
@Data
public class StartPipelineDTO extends BaseStartDTO {

    @NotNull(message = "pipelineId cannot be null")
    private Long pipelineId;

    @NotNull(message = "runMode cannot be null")
    private PipelineRunMode runMode = PipelineRunMode.ALL;

    public String getContainerName() {
        return ContainerNames.pipelineContainer(pipelineId);
    }

}
