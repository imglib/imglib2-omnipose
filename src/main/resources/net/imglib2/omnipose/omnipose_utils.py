# These imports are required for Appose calls to work on Windows platforms.
import os
import time
from importlib.metadata import version
from typing import TYPE_CHECKING

import numpy as np
import torch
from omnipose import io, models


def check_appose_managed_memory() -> None:
    """Fail early if the installed appose package lacks managed shared memory support."""
    try:
        import appose.memory
    except ModuleNotFoundError:
        raise RuntimeError(
            f"The installed appose ({version('appose')}) does not support managed shared memory. "
            "The pixi.toml of this project pins appose-python to the chunky branch (rev 27cdf4c6)."
        )
    if os.environ.get("APPOSE_SHM") is None:
        raise RuntimeError(
            "The Appose service did not advertise a managed shared memory backend (APPOSE_SHM unset). "
            f"Is the Java side on the chunky branch? Found appose {version('appose')}."
        )


def get_torch_device(use_gpu: bool) -> tuple[bool, torch.device]:
    """Check torch device availability and returns a tupple (use_gpu: bool, device: torch.device) using the best available backend: CUDA > MPS > CPU."""
    if not use_gpu:
        return False, torch.device("cpu")

    if torch.cuda.is_available():
        return True, torch.device("cuda")

    if torch.backends.mps.is_available():
        return True, torch.device("mps")

    return False, torch.device("cpu")


# %%
check_appose_managed_memory()
