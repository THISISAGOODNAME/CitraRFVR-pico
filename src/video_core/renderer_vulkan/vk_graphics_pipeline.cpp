// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

#include <boost/container/static_vector.hpp>

#include "common/alignment.h"
#include "common/hash.h"
#include "common/microprofile.h"
#include "video_core/renderer_vulkan/pica_to_vk.h"
#include "video_core/renderer_vulkan/vk_graphics_pipeline.h"
#include "video_core/renderer_vulkan/vk_instance.h"
#include "video_core/renderer_vulkan/vk_render_manager.h"
#include "video_core/renderer_vulkan/vk_shader_util.h"

namespace Vulkan {

MICROPROFILE_DEFINE(Vulkan_Pipeline, "Vulkan", "Pipeline Building", MP_RGB(0, 192, 32));

vk::ShaderStageFlagBits MakeShaderStage(std::size_t index) {
    switch (index) {
    case 0:
        return vk::ShaderStageFlagBits::eVertex;
    case 1:
        return vk::ShaderStageFlagBits::eFragment;
    case 2:
        return vk::ShaderStageFlagBits::eGeometry;
    default:
        LOG_CRITICAL(Render_Vulkan, "Invalid shader stage index!");
        UNREACHABLE();
    }
    return vk::ShaderStageFlagBits::eVertex;
}

u64 StaticPipelineInfo::OptimizedHash(const Instance& instance) const {
    u64 info_hash = Common::HashCombine(
        shader_ids[0], shader_ids[1], shader_ids[2], Common::ComputeStructHash64(vertex_layout),
        Common::ComputeStructHash64(attachments), Common::ComputeStructHash64(blending));

    if (!instance.IsExtendedDynamicStateSupported()) {
        info_hash = Common::HashCombine(info_hash, Common::ComputeStructHash64(rasterization),
                                        Common::ComputeStructHash64(depth_stencil));
    }

    return info_hash;
}

u16 PipelineInfo::GetFinalColorWriteMask(const Instance& instance) {
    u16 color_write_mask = state.blending.color_write_mask;
    const bool is_logic_op_emulated =
        instance.NeedsLogicOpEmulation() && !state.blending.blend_enable;
    const bool is_logic_op_noop = state.blending.logic_op == Pica::FramebufferRegs::LogicOp::NoOp;
    if (is_logic_op_emulated && is_logic_op_noop) {
        // Color output is disabled by logic operation. We use color write mask to skip
        // color but allow depth write.
        color_write_mask = 0;
    }
    return color_write_mask;
}

namespace {
std::atomic<VkPipelineCache> stand_in_driver_cache{VK_NULL_HANDLE};
} // namespace

void SetStandInDriverCache(vk::PipelineCache cache) {
    stand_in_driver_cache.store(static_cast<VkPipelineCache>(cache), std::memory_order_release);
}

Shader::Shader(const Instance& instance) : device{instance.GetDevice()} {}

Shader::Shader(const Instance& instance, std::span<const u32> spirv) : Shader{instance} {
    module = CompileSPV(spirv, instance.GetDevice());
    MarkDone();
}

Shader::Shader(const Instance& instance, vk::ShaderStageFlagBits stage, std::string code)
    : Shader{instance} {
    module = Compile(code, stage, instance.GetDevice());
    MarkDone();
}

Shader::~Shader() {
    if (device && module) {
        device.destroyShaderModule(module);
    }
}

bool Shader::CompileIfUnclaimed() {
    if (!compile || compile_claimed.test_and_set()) {
        return false;
    }
    compile();
    compile = {};
    return true;
}

GraphicsPipeline::GraphicsPipeline(const Instance& instance_, RenderManager& renderpass_cache_,
                                   const PipelineInfo& info_, vk::PipelineCache pipeline_cache_,
                                   vk::PipelineLayout layout_, std::array<Shader*, 3> stages_,
                                   Common::ThreadWorker* worker_, PipelineParts* parts_)
    : instance{instance_}, renderpass_cache{renderpass_cache_}, worker{worker_}, parts{parts_},
      pipeline_layout{layout_}, pipeline_cache{pipeline_cache_}, info{info_}, stages{stages_} {}

GraphicsPipeline::~GraphicsPipeline() = default;

bool GraphicsPipeline::TryBuild(bool wait_built) {
    // The pipeline is currently being compiled. We can either wait for it
    // or skip the draw.
    if (is_pending) {
        return wait_built;
    }

    // If the shaders haven't been compiled yet, we cannot proceed unless waiting.
    const bool shaders_pending = std::any_of(
        stages.begin(), stages.end(), [](Shader* shader) { return shader && !shader->IsDone(); });

    // Ask the driver if it can give us the pipeline quickly.
    if (!shaders_pending && instance.IsPipelineCreationCacheControlSupported() && Build(true)) {
        return true;
    }

    // Fallback to (a)synchronous compilation
    worker->QueueWork([this] {
        if (!build_claimed.test_and_set()) {
            Build();
        }
    });
    is_pending = true;
    return wait_built;
}

bool GraphicsPipeline::BuildNowOrWait() {
    if (IsDone()) {
        return false;
    }
    if (!build_claimed.test_and_set()) {
        Build();
        return true;
    }
    WaitDone();
    return false;
}

bool GraphicsPipeline::Build(bool fail_on_compile_required) {
    MICROPROFILE_SCOPE(Vulkan_Pipeline);

    const u32 stride_alignment = instance.GetMinVertexStrideAlignment();
    std::array<vk::VertexInputBindingDescription, MAX_VERTEX_BINDINGS> bindings;
    for (u32 i = 0; i < info.state.vertex_layout.binding_count; i++) {
        const auto& binding = info.state.vertex_layout.bindings[i];
        bindings[i] = vk::VertexInputBindingDescription{
            .binding = binding.binding,
            .stride = Common::AlignUp(binding.byte_count.Value(), stride_alignment),
            .inputRate = binding.fixed.Value() ? vk::VertexInputRate::eInstance
                                               : vk::VertexInputRate::eVertex,
        };
    }

    std::array<vk::VertexInputAttributeDescription, MAX_VERTEX_ATTRIBUTES> attributes;
    for (u32 i = 0; i < info.state.vertex_layout.attribute_count; i++) {
        const auto& attr = info.state.vertex_layout.attributes[i];
        const FormatTraits& traits = instance.GetTraits(attr.type, attr.size);
        attributes[i] = vk::VertexInputAttributeDescription{
            .location = attr.location,
            .binding = attr.binding,
            .format = traits.native,
            .offset = attr.offset,
        };

        // At the end there's always the fixed binding which takes up
        // at least 16 bytes so we should always be able to alias.
        if (traits.needs_emulation) {
            const FormatTraits& comp_four_traits = instance.GetTraits(attr.type, 4);
            attributes[i].format = comp_four_traits.native;
        }
    }

    const vk::PipelineVertexInputStateCreateInfo vertex_input_info = {
        .vertexBindingDescriptionCount = info.state.vertex_layout.binding_count,
        .pVertexBindingDescriptions = bindings.data(),
        .vertexAttributeDescriptionCount = info.state.vertex_layout.attribute_count,
        .pVertexAttributeDescriptions = attributes.data(),
    };

    const vk::PipelineInputAssemblyStateCreateInfo input_assembly = {
        .topology = PicaToVK::PrimitiveTopology(info.state.rasterization.topology),
        .primitiveRestartEnable = false,
    };

    const vk::PipelineRasterizationStateCreateInfo raster_state = {
        .depthClampEnable = false,
        .rasterizerDiscardEnable = false,
        .cullMode = PicaToVK::CullMode(info.state.rasterization.cull_mode,
                                       info.state.rasterization.flip_viewport),
        .frontFace = PicaToVK::FrontFace(info.state.rasterization.cull_mode),
        .depthBiasEnable = false,
        .lineWidth = 1.0f,
    };

    const vk::PipelineMultisampleStateCreateInfo multisampling = {
        .rasterizationSamples = vk::SampleCountFlagBits::e1,
        .sampleShadingEnable = false,
    };

    const auto& blending = info.state.blending;
    auto src_color_factor = PicaToVK::BlendFunc(blending.src_color_blend_factor);
    auto dst_color_factor = PicaToVK::BlendFunc(blending.dst_color_blend_factor);
    auto color_op = PicaToVK::BlendEquation(blending.color_blend_eq);
    auto src_alpha_factor = PicaToVK::BlendFunc(blending.src_alpha_blend_factor);
    auto dst_alpha_factor = PicaToVK::BlendFunc(blending.dst_alpha_blend_factor);
    auto alpha_op = PicaToVK::BlendEquation(blending.alpha_blend_eq);

    // Blending with min/max equations is emulated in the fragment shader so
    // configure blending to not modify the incoming fragment color.
    if (blending.rgb_blend_emulation) {
        src_color_factor = vk::BlendFactor::eOne;
        dst_color_factor = vk::BlendFactor::eZero;
        color_op = vk::BlendOp::eAdd;
    }
    if (blending.alpha_blend_emulation) {
        src_alpha_factor = vk::BlendFactor::eOne;
        dst_alpha_factor = vk::BlendFactor::eZero;
        alpha_op = vk::BlendOp::eAdd;
    }

    const vk::PipelineColorBlendAttachmentState colorblend_attachment = {
        .blendEnable = blending.blend_enable,
        .srcColorBlendFactor = src_color_factor,
        .dstColorBlendFactor = dst_color_factor,
        .colorBlendOp = color_op,
        .srcAlphaBlendFactor = src_alpha_factor,
        .dstAlphaBlendFactor = dst_alpha_factor,
        .alphaBlendOp = alpha_op,
        .colorWriteMask =
            static_cast<vk::ColorComponentFlags>(info.GetFinalColorWriteMask(instance)),
    };

    const vk::PipelineColorBlendStateCreateInfo color_blending = {
        .logicOpEnable = !info.state.blending.blend_enable && !instance.NeedsLogicOpEmulation(),
        .logicOp = PicaToVK::LogicOp(info.state.blending.logic_op),
        .attachmentCount = 1,
        .pAttachments = &colorblend_attachment,
        .blendConstants = std::array{1.0f, 1.0f, 1.0f, 1.0f},
    };

    const vk::Viewport viewport = {
        .x = 0.0f,
        .y = 0.0f,
        .width = 1.0f,
        .height = 1.0f,
        .minDepth = 0.0f,
        .maxDepth = 1.0f,
    };

    const vk::Rect2D scissor = {
        .offset = {0, 0},
        .extent = {1, 1},
    };

    const vk::PipelineViewportStateCreateInfo viewport_info = {
        .viewportCount = 1,
        .pViewports = &viewport,
        .scissorCount = 1,
        .pScissors = &scissor,
    };

    boost::container::static_vector<vk::DynamicState, 14> dynamic_states = {
        vk::DynamicState::eViewport,           vk::DynamicState::eScissor,
        vk::DynamicState::eStencilCompareMask, vk::DynamicState::eStencilWriteMask,
        vk::DynamicState::eStencilReference,   vk::DynamicState::eBlendConstants,
    };

    if (instance.IsExtendedDynamicStateSupported()) {
        constexpr std::array extended = {
            vk::DynamicState::eCullModeEXT,        vk::DynamicState::eDepthCompareOpEXT,
            vk::DynamicState::eDepthTestEnableEXT, vk::DynamicState::eDepthWriteEnableEXT,
            vk::DynamicState::eFrontFaceEXT,       vk::DynamicState::ePrimitiveTopologyEXT,
            vk::DynamicState::eStencilOpEXT,       vk::DynamicState::eStencilTestEnableEXT,
        };
        dynamic_states.insert(dynamic_states.end(), extended.begin(), extended.end());
    }

    const vk::PipelineDynamicStateCreateInfo dynamic_info = {
        .dynamicStateCount = static_cast<u32>(dynamic_states.size()),
        .pDynamicStates = dynamic_states.data(),
    };

    const vk::StencilOpState stencil_op_state = {
        .failOp = PicaToVK::StencilOp(info.state.depth_stencil.stencil_fail_op),
        .passOp = PicaToVK::StencilOp(info.state.depth_stencil.stencil_pass_op),
        .depthFailOp = PicaToVK::StencilOp(info.state.depth_stencil.stencil_depth_fail_op),
        .compareOp = PicaToVK::CompareFunc(info.state.depth_stencil.stencil_compare_op),
    };

    const vk::PipelineDepthStencilStateCreateInfo depth_info = {
        .depthTestEnable = static_cast<u32>(info.state.depth_stencil.depth_test_enable.Value()),
        .depthWriteEnable = static_cast<u32>(info.state.depth_stencil.depth_write_enable.Value()),
        .depthCompareOp = PicaToVK::CompareFunc(info.state.depth_stencil.depth_compare_op),
        .depthBoundsTestEnable = false,
        .stencilTestEnable = static_cast<u32>(info.state.depth_stencil.stencil_test_enable.Value()),
        .front = stencil_op_state,
        .back = stencil_op_state,
    };

    u32 shader_count = 0;
    std::array<vk::PipelineShaderStageCreateInfo, MAX_SHADER_STAGES> shader_stages;
    for (std::size_t i = 0; i < stages.size(); i++) {
        Shader* shader = stages[i];
        if (!shader) {
            continue;
        }

        if (!shader->IsDone()) {
            if (!shader->CompileIfUnclaimed()) {
                shader->WaitDone();
            }
        }
        shader_stages[shader_count++] = vk::PipelineShaderStageCreateInfo{
            .stage = MakeShaderStage(i),
            .module = shader->Handle(),
            .pName = "main",
        };
    }

    const u32 rate_log2 = StandInShadingRateOf(info.state.shader_ids[1]);

    vk::GraphicsPipelineCreateInfo pipeline_info = {
        .stageCount = shader_count,
        .pStages = shader_stages.data(),
        .pVertexInputState = &vertex_input_info,
        .pInputAssemblyState = &input_assembly,
        .pViewportState = &viewport_info,
        .pRasterizationState = &raster_state,
        .pMultisampleState = &multisampling,
        .pDepthStencilState = &depth_info,
        .pColorBlendState = &color_blending,
        .pDynamicState = &dynamic_info,
        .layout = pipeline_layout,
        .renderPass = renderpass_cache.GetRenderpass(info.state.attachments.color,
                                                     info.state.attachments.depth, false),
    };

    if (fail_on_compile_required) {
        pipeline_info.flags |= vk::PipelineCreateFlagBits::eFailOnPipelineCompileRequiredEXT;
    }

    vk::PipelineFragmentShadingRateStateCreateInfoKHR rate_info = {
        .fragmentSize = vk::Extent2D{1u << rate_log2, 1u << rate_log2},
    };
    rate_info.combinerOps[0] = vk::FragmentShadingRateCombinerOpKHR::eKeep;
    rate_info.combinerOps[1] = vk::FragmentShadingRateCombinerOpKHR::eKeep;
    if (rate_log2 != 0) {
        pipeline_info.pNext = &rate_info;
    }

    if (parts) {
        const bool dynamic = instance.IsExtendedDynamicStateSupported();
        const u64 attachments_hash = Common::ComputeStructHash64(info.state.attachments);
        const u64 raster_hash = dynamic ? 0 : Common::ComputeStructHash64(info.state.rasterization);
        const u64 depth_hash = dynamic ? 0 : Common::ComputeStructHash64(info.state.depth_stencil);
        const auto module_id = [](const Shader* shader) {
            return static_cast<u64>(reinterpret_cast<std::uintptr_t>(shader));
        };
        using Subset = vk::GraphicsPipelineLibraryFlagBitsEXT;
        using States = boost::container::static_vector<vk::DynamicState, 8>;

        const auto get_part = [&](u64 key, Subset subset, vk::GraphicsPipelineCreateInfo part_info,
                                  const States& states) -> vk::Pipeline {
            PipelinePart& part = parts->Get(key);
            if (part.is_built.load(std::memory_order_acquire)) {
                return *part.pipeline;
            }
            std::unique_lock lock{part.build_mutex, std::defer_lock};
            if (!fail_on_compile_required) {
                lock.lock();
            } else if (!lock.try_lock()) {
                return nullptr;
            }
            if (!part.is_built.load(std::memory_order_acquire)) {
                const vk::PipelineDynamicStateCreateInfo part_dynamic = {
                    .dynamicStateCount = static_cast<u32>(states.size()),
                    .pDynamicStates = states.data(),
                };
                const bool with_rate =
                    rate_log2 != 0 && (subset == Subset::ePreRasterizationShaders ||
                                       subset == Subset::eFragmentShader);
                vk::PipelineFragmentShadingRateStateCreateInfoKHR part_rate = rate_info;
                part_rate.pNext = nullptr;
                const vk::GraphicsPipelineLibraryCreateInfoEXT library_info = {
                    .pNext = with_rate ? &part_rate : nullptr,
                    .flags = subset,
                };
                part_info.pNext = &library_info;
                part_info.pDynamicState = &part_dynamic;
                part_info.flags = vk::PipelineCreateFlagBits::eLibraryKHR;
                if (fail_on_compile_required) {
                    part_info.flags |=
                        vk::PipelineCreateFlagBits::eFailOnPipelineCompileRequiredEXT;
                }
                vk::PipelineCache part_cache = pipeline_cache;
                const bool is_shared_trivial_vs =
                    subset == Subset::ePreRasterizationShaders && info.state.shader_ids[0] == 0 &&
                    info.state.shader_ids[2] == 0;
                if ((subset == Subset::eFragmentShader &&
                     IsStandInShader(info.state.shader_ids[1])) ||
                    is_shared_trivial_vs) {
                    if (const VkPipelineCache own =
                            stand_in_driver_cache.load(std::memory_order_acquire)) {
                        part_cache = vk::PipelineCache{own};
                    }
                }
                auto part_result =
                    instance.GetDevice().createGraphicsPipelineUnique(part_cache, part_info);
                if (part_result.result == vk::Result::eErrorPipelineCompileRequiredEXT) {
                    return nullptr;
                }
                ASSERT_MSG(part_result.result == vk::Result::eSuccess,
                           "Pipeline part creation failed!");
                part.pipeline = std::move(part_result.value);
                part.is_built.store(true, std::memory_order_release);
            }
            return *part.pipeline;
        };

        std::array<vk::Pipeline, 4> libraries;
        States layout_states;
        States vertex_states = {vk::DynamicState::eViewport, vk::DynamicState::eScissor};
        States fragment_states = {vk::DynamicState::eStencilCompareMask,
                                  vk::DynamicState::eStencilWriteMask,
                                  vk::DynamicState::eStencilReference};
        const States blend_states = {vk::DynamicState::eBlendConstants};
        if (dynamic) {
            layout_states.push_back(vk::DynamicState::ePrimitiveTopologyEXT);
            vertex_states.push_back(vk::DynamicState::eCullModeEXT);
            vertex_states.push_back(vk::DynamicState::eFrontFaceEXT);
            fragment_states.push_back(vk::DynamicState::eDepthCompareOpEXT);
            fragment_states.push_back(vk::DynamicState::eDepthTestEnableEXT);
            fragment_states.push_back(vk::DynamicState::eDepthWriteEnableEXT);
            fragment_states.push_back(vk::DynamicState::eStencilOpEXT);
            fragment_states.push_back(vk::DynamicState::eStencilTestEnableEXT);
        }

        std::array<vk::PipelineShaderStageCreateInfo, 2> vertex_part_stages;
        u32 vertex_part_stage_count = 0;
        const vk::PipelineShaderStageCreateInfo* fragment_part_stage = nullptr;
        for (u32 i = 0; i < shader_count; i++) {
            if (shader_stages[i].stage == vk::ShaderStageFlagBits::eFragment) {
                fragment_part_stage = &shader_stages[i];
            } else {
                vertex_part_stages[vertex_part_stage_count++] = shader_stages[i];
            }
        }

        const u64 rate_key =
            rate_log2 != 0 ? Common::HashCombine(u64{0x52415445}, u64{rate_log2}) : u64{0};
        libraries[0] =
            get_part(Common::HashCombine(u64{1}, raster_hash,
                                         Common::ComputeStructHash64(info.state.vertex_layout)),
                     Subset::eVertexInputInterface,
                     vk::GraphicsPipelineCreateInfo{
                         .pVertexInputState = &vertex_input_info,
                         .pInputAssemblyState = &input_assembly,
                     },
                     layout_states);
        libraries[1] = get_part(Common::HashCombine(u64{2}, raster_hash, attachments_hash,
                                                    module_id(stages[0]), module_id(stages[2])) ^
                                    rate_key,
                                Subset::ePreRasterizationShaders,
                                vk::GraphicsPipelineCreateInfo{
                                    .stageCount = vertex_part_stage_count,
                                    .pStages = vertex_part_stages.data(),
                                    .pViewportState = &viewport_info,
                                    .pRasterizationState = &raster_state,
                                    .layout = pipeline_layout,
                                    .renderPass = pipeline_info.renderPass,
                                },
                                vertex_states);
        libraries[2] = get_part(
            Common::HashCombine(u64{3}, depth_hash, attachments_hash, module_id(stages[1])) ^
                rate_key,
            Subset::eFragmentShader,
            vk::GraphicsPipelineCreateInfo{
                .stageCount = fragment_part_stage ? 1u : 0u,
                .pStages = fragment_part_stage,
                .pMultisampleState = &multisampling,
                .pDepthStencilState = &depth_info,
                .layout = pipeline_layout,
                .renderPass = pipeline_info.renderPass,
            },
            fragment_states);
        libraries[3] =
            get_part(Common::HashCombine(
                         u64{4}, attachments_hash, Common::ComputeStructHash64(info.state.blending),
                         u64{colorblend_attachment.blendEnable},
                         u64{static_cast<u32>(colorblend_attachment.colorWriteMask)}) ^
                         rate_key,
                     Subset::eFragmentOutputInterface,
                     vk::GraphicsPipelineCreateInfo{
                         .pMultisampleState = &multisampling,
                         .pColorBlendState = &color_blending,
                         .renderPass = pipeline_info.renderPass,
                     },
                     blend_states);
        if (std::any_of(libraries.begin(), libraries.end(),
                        [](vk::Pipeline part) { return !part; })) {
            return false;
        }

        const vk::PipelineLibraryCreateInfoKHR library_list = {
            .libraryCount = static_cast<u32>(libraries.size()),
            .pLibraries = libraries.data(),
        };
        vk::GraphicsPipelineCreateInfo linked_info = {
            .pNext = &library_list,
            .layout = pipeline_layout,
            .renderPass = pipeline_info.renderPass,
        };
        if (fail_on_compile_required) {
            linked_info.flags |= vk::PipelineCreateFlagBits::eFailOnPipelineCompileRequiredEXT;
        }
        auto result =
            instance.GetDevice().createGraphicsPipelineUnique(pipeline_cache, linked_info);
        if (result.result == vk::Result::eErrorPipelineCompileRequiredEXT) {
            return false;
        }
        ASSERT_MSG(result.result == vk::Result::eSuccess, "Putting a pipeline together failed!");
        pipeline = std::move(result.value);
    } else {
        auto result =
            instance.GetDevice().createGraphicsPipelineUnique(pipeline_cache, pipeline_info);
        if (result.result == vk::Result::eSuccess) {
            pipeline = std::move(result.value);
        } else if (result.result == vk::Result::eErrorPipelineCompileRequiredEXT) {
            return false;
        } else {
            UNREACHABLE_MSG("Graphics pipeline creation failed!");
        }
    }

    MarkDone();
    return true;
}

} // namespace Vulkan
