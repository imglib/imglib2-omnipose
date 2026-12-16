###
# #%L
# Running Omnipose from Java with Appose, using ImgLib2 data structure.
# %%
# Copyright (C) 2026 Appose developpers
# %%
# Redistribution and use in source and binary forms, with or without modification,
# are permitted provided that the following conditions are met:
# 
# 1. Redistributions of source code must retain the above copyright notice, this
#    list of conditions and the following disclaimer.
# 
# 2. Redistributions in binary form must reproduce the above copyright notice,
#    this list of conditions and the following disclaimer in the documentation
#    and/or other materials provided with the distribution.
# 
# 3. Neither the name of the ImgLib2 nor the names of its contributors
#    may be used to endorse or promote products derived from this software without
#    specific prior written permission.
# 
# THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
# ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
# WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
# IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
# INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
# BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
# DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
# LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE
# OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED
# OF THE POSSIBILITY OF SUCH DAMAGE.
# #L%
###
###############################################################################
# AUXILIARY FUNCTIONS
###############################################################################


def manage_channels_index(
    cell: int | None = None, nuclei: int | None = None
) -> list[int]:
    """Manage input channels list [cell_channel, nuclei_channel] for Omnipose.
    TODO: Rework. We must have None for single channel images."""
    if cell is not None and nuclei is not None:
        return [cell, nuclei]
    if cell is not None:
        return [cell, 0]
    if nuclei is not None:
        ## Cp doc: first channel as 0=grayscale, 1=red, 2=green, 3=blue; and set the second channel to zero, e.g. channels = [0,0] if you want to segment nuclei in grayscale or for single channel images, or channels = [3,0] if you want to segment blue nuclei.
        return [nuclei, 0]
    raise ValueError(
        "At least one of 'cell' or 'nuclei' channel must be specified by the user."
    )


###############################################################################
# PROCESSING FUNCTIONS
###############################################################################


def run_omnipose(
    img: np.ndarray, kwargs: dict
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Runs Omnipose on a single image with the given parameters.
    Refer to Omnipose documentation for kwargs list."""

    # This is the model specified in the params.
    custom_model = kwargs.get("custom_model", None)
    selected_model = (
        kwargs.get("model_name", "bact_phase_omni") if custom_model is None else None
    )

    # This is the model that was previously initialized in the omnipose_init script.
    previously_initialized_model = globals().get("previous_model_name", None)

    # Do we have a model already initialized in globals?
    model: OmniModel | None = globals().get("model", None)

    # Does it match the model specified in the params?
    if (
        previously_initialized_model is not None
        and previously_initialized_model != selected_model
    ):
        model = None  # Force reinitialization

    # The name of the model whose reuse we already announced in a previous
    # task, to avoid repeating the message for every time point.
    announced_model = globals().get("announced_model", None)

    if model is None:
        model_name = selected_model if selected_model else custom_model
        start_time = time.time()
        task.update(message=f"Loading model {model_name}")

        model = models.OmniModel(
            model_type=selected_model,
            pretrained_model=custom_model,
            gpu=kwargs.get("use_gpu", False),
            device=kwargs.get("device", None),
        )
        task.update(
            message=f"Model {model_name} loaded in {time.time() - start_time:.2f} s."
        )
        task.export(model=model)
        task.export(
            previous_model_name=selected_model if selected_model else custom_model
        )
        task.export(announced_model=model_name)
    elif announced_model != previously_initialized_model:
        task.update(message=f"Model {previously_initialized_model} already loaded.")
        task.export(announced_model=previously_initialized_model)

    # Check if we need to pre-process the dimensions of the image
    channel_axis = kwargs.get("channel_axis", None)
    z_axis = kwargs.get("z_axis", None)
    time_axis = kwargs.get("time_axis", None)
    stitch_threshold = kwargs.get("stitch_threshold", 0.0)
    do_3D = kwargs.get("use_3D", False)

    if time_axis is not None and z_axis is None:
        # The only way to process T axis in batch is to fake it as a Z-axis and prevent stitching.
        z_axis = time_axis
        stitch_threshold = 0.0  # force no stitching
        do_3D = False  # force 2D processing

    # If we don't do that the image are resized like crazy, and the eval crashes.
    rescale_factor = 1.0

    # eval() does not expose per-tile progress callbacks, so we send progress
    # messages from a background thread while it runs. Task messages can be
    # sent from multiple threads (they are serialized by the worker lock).
    if appose_mode:
        import threading

        heartbeat_stop = threading.Event()
        heartbeat_start = time.time()

        def heartbeat() -> None:
            while not heartbeat_stop.wait(1.0):
                elapsed = time.time() - heartbeat_start
                task.update(message=f"Segmenting... {elapsed:.0f} s")

        threading.Thread(target=heartbeat, daemon=True).start()

    try:
        result = model.eval(
            img,
            channels=kwargs.get("channels", [0, 0]),
            diameter=kwargs.get("diameter", 30),
            do_3D=do_3D,
            anisotropy=kwargs.get("anisotropy", 1.0),
            stitch_threshold=stitch_threshold,
            z_axis=z_axis,
            channel_axis=channel_axis,
            resample=kwargs.get("resample", True),
            rescale_factor=rescale_factor,
            normalize=kwargs.get("normalize", True),
            flow_threshold=kwargs.get("flow_threshold", 0.4),
            mask_threshold=kwargs.get("mask_threshold", 0.0),
            min_size=kwargs.get("min_size", 15),
            niter=kwargs.get("niter", None),
            tile_overlap=kwargs.get("tile_overlap", 0.1),
        )
    finally:
        if appose_mode:
            heartbeat_stop.set()
    return result


###############################################################################
# MAIN PROGRAM
###############################################################################

appose_mode = "task" in globals()
if appose_mode:
    if TYPE_CHECKING:
        from appose.python_worker import Task

        task: Task

    from appose import NDArray
    from appose.python_worker import Task

    task = globals()["task"]
else:
    import os

    from appose.python_worker import Task
    from cp_utils import get_torch_device

    sample_folder = "../../../samples/"  # When you run this script from its location.
    task = Task()

# load arguments and input from Appose task
if appose_mode:
    input_image = globals()["input"].ndarray()

    cell_channel_index: int | None = globals()["chan1"]
    nuclei_channel_index: int | None = globals()["chan2"]
    channel_axis: int | None = globals()["channel_axis"]
    stitch_threshold: float = globals()["stitch_threshold"]
    z_axis: int = globals()["z_axis"]
    time_axis: int | None = globals()["t_axis"]
    anisotropy: float = globals()["anisotropy"]
    niter: int | None = globals()["niter"]
    use_gpu: bool = globals()["use_gpu"]
    label_dtype: str = globals()["output_dtype"]

    if channel_axis is None:
        channels = None
    else:
        channels = manage_channels_index(cell_channel_index, nuclei_channel_index)
    anisotropy = anisotropy if anisotropy > 0 else None
else:
    test_file = "testImg_XYT.tif"
    time_axis = 0
    z_axis = None
    channel_axis = None

    file = os.path.join(sample_folder, test_file)
    input_image = io.imread(file)
    custom_model = None
    model_name = "cyto3"
    diameter = 30
    channels = [0, 1]
    use_3D = False
    stitch_threshold = 0
    anisotropy = None
    compute_flows = True
    resample = True
    normalize = True
    flow_threshold = 0.4
    mask_threshold = 0.0
    min_size = 15
    tile_overlap = 0.1
    niter = None
    use_gpu = False

use_gpu, device = get_torch_device(use_gpu)

# Only announce the start once per worker session, to avoid repeating the
# message for every task of a time series.
if globals().get("announced_start", None) != device:
    task.update(message=f"Start Omnipose (device={device})")
    task.export(announced_start=device)

start_time = time.time()
result = run_omnipose(
    input_image,
    kwargs={
        "model_name": model_name,
        "custom_model": custom_model,
        "channels": channels,
        "diameter": diameter,
        "use_3D": use_3D,
        "stitch_threshold": stitch_threshold,
        "anisotropy": anisotropy,
        "z_axis": z_axis,
        "channel_axis": channel_axis,
        "time_axis": time_axis,
        "use_gpu": use_gpu,
        "device": device,
        "resample": resample,
        "normalize": normalize,
        "flow_threshold": flow_threshold,
        "mask_threshold": mask_threshold,
        "min_size": min_size,
        "tile_overlap": tile_overlap,
        "niter": niter,
    },
)
end_time = time.time()

# Massage outputs. Omnipose's eval prepends a batch dim for 2D inputs, but
# not when a z axis is present. So match the returned shape to the expected
# one: the input shape without its channel axis. Drop the leading dim only
# when the result has exactly one dim more and it is a singleton, so that
# genuine singleton axes (a single z slice, a single channel) survive.
expected_ndim = input_image.ndim - (1 if channel_axis is not None else 0)
masks = result.masks
if masks.ndim == expected_ndim + 1 and masks.shape[0] == 1:
    masks = masks[0]
n_objects = int(np.max(masks)) if masks.size else 0

if compute_flows:
    # Take the result.flows list and extract the tgb ndarray field, and concatenate them on a new axis.
    flows = np.stack([flow.rgb for flow in result.flows], axis=0)
    # Move the last axis (C axis) to before Y and X. There might other dims before.
    flows = np.moveaxis(flows, -1, -3) if compute_flows else None
    # Same shape-matching rule as for the masks above: the flows carry one
    # extra channel dim, and we drop a leading singleton only when the shape
    # has one dim too many.
    if flows.ndim == expected_ndim + 2 and flows.shape[0] == 1:
        flows = flows[0]

if appose_mode:
    # Return the outputs as named shared-memory NDArrays. The released
    # appose package encodes plain NumPy arrays as opaque proxy objects, so
    # we copy them into fresh shared-memory blocks ourselves. The Java side
    # copies the pixels out and frees the blocks right after.
    task.outputs["labels"] = NDArray.copy_of(masks.astype(label_dtype))
    if compute_flows:
        task.outputs["flows"] = NDArray.copy_of(flows)
    # Let the calling process report the object count in its final message.
    task.outputs["n_objects"] = n_objects
else:
    save_path = os.path.join(sample_folder, test_file.replace(".tif", "_masks.tif"))
    io.imsave(save_path, masks.astype(np.uint16))
    if compute_flows:
        save_path = os.path.join(sample_folder, test_file.replace(".tif", "_flows.tif"))
        io.imsave(save_path, flows[0].astype(np.float32))

task.update(
    message=f"Segmentation done in {end_time - start_time:.2f} s, {n_objects} objects found."
)
