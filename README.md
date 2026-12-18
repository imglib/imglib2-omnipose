<div align="center">
  <img src="src/main/resources/images/omniposelogo.png" alt="Omnipose logo" width="128" />
</div>

[![Build Status](https://github.com/imglib/imglib2-omnipose/actions/workflows/build.yml/badge.svg)](https://github.com/imglib/imglib2-omnipose/actions/workflows/build.yml)

# ImgLib2-Omnipose

Run [Omnipose](https://omnipose.readthedocs.io/) segmentation from Java on ImgLib2 images, using [Appose](https://github.com/apposed/appose).

imglib2-omnipose is a bridge library: it sends ImgLib2 images to an Omnipose Python environment managed by Appose, and gets label images (and optionally flow images) back, with no pixel copies along the way. It handles arbitrary axis orders, time series, progress reporting and cancellation.

## Basic usage

```java
RandomAccessibleInterval< UnsignedShortType > img = ...;
AxisInfo axisInfo = AxisInfo.XYT;

OmniposeParameters params = OmniposeParameters.builder()
        .model( OmniposeBuiltinModels.BACT_OMNI )
        .diameter( 6. ) // in pixels
        .build();

OmniposeOutput< UnsignedShortType > output =
        Omnipose.omnipose( img, axisInfo, params, buildListener, taskListener );

output.labels;  // the label image
```

For more control, use `OmniposeRunner` directly, and `OmniposeRunnerWrapper` to process a time series frame by frame, with progress and cancellation.

## Features

- The Python environment is built on demand (pixi), once per machine, and the worker process is shared and reused across calls. So subsequent calls will be much faster then the first one (also, see below).
- Works with any X/Y/C/Z/T axis order; time series are processed time point by time point, with progress reporting and cancellation.
- The label image type can be chosen (default `UnsignedShortType`, `UnsignedIntType` for more than 65k labels).

## First run and benchmarks

ImgLib2-Omnipose is based on Appose, so the first time you run it, all the Python tool and environment needed to run it will be installed. Depending on what you have on your machine, this may take some time.

The following discussion is likely to apply to all tools ported via Appose.

First, Appose checks for the pixi executable on the machine and downloads it if it is missing (a few seconds), then installs the Omnipose environment: it downloads the conda and pip packages, torch being by far the largest. On a machine that has never installed them, this takes under a minute on a fast connection (measured about 40 seconds, pixi download included), more on a slower one. Progress is reported to the build listener. This happens only once per machine: the environment is then cached on disk, and later calls just verify it, which takes a few seconds.

Starting a new worker takes a few seconds (about 3 seconds here, importing torch). The very first launch, right after the environment is installed, takes longer (about 25 seconds here) because torch's files are read from disk for the first time. Loading a model takes well under a second. The first segmentation of a session may run slightly slower while torch warms up; after that, a 1824×1896 image with 768 cells segments in about 2.6 seconds. The worker process that runs Omnipose is not shut down after a call either: it stays idle for a few minutes, keeping the Omnipose model loaded in memory. Calls made within that window reuse it and skip the startup and model loading altogether.

Measured on the development machine (Apple Silicon Mac, fast connection), for a 1824×1896 image with 768 cells:

| Step | Fully cold (first install) | Env already installed | Worker already running |
|---|---|---|---|
| Pixi download | ~5 s | 0 s | 0 s |
| Environment install | ~40 s | ~0.4 s (verification) | 0 s |
| Worker start (import torch) | ~25 s (first launch) | ~3 s | 0 s |
| Model load | ~0.2 s | ~0.2 s | 0 s |
| Segmentation | ~2.6 s | ~2.6 s | ~2.6 s |
| **Total** | **~70 s** | **~6 s** | **~3 s** |

## Screenshots

![Segmentation of bacteria](doc/OmniposeScreenshot.png)

## Requirements

- Java 21 or later.
- A CUDA-capable GPU is used when available on Linux and Windows; macOS uses the CPU (with Metal acceleration where torch supports it).

## See also

- [Omnipose](https://omnipose.readthedocs.io/), the segmentation algorithm this lib implements.
- [Appose](https://github.com/apposed/appose), the Java/Python bridge.
- The Fiji plugin and TrackMate detector for Omnipose, in the [fiji-omnipose](https://github.com/Image-Analysis-Hub/fiji-omnipose/) repository, that is based on this repo.

## Citation

If you use this code in your scientific work, please cite the Omnipose paper: 

>  Cutler, K.J., Stringer, C., Lo, T.W. *et al.* Omnipose: a high-precision morphology-independent solution for bacterial cell segmentation. *Nat Methods* **19**, 1438–1448 (2022). https://doi.org/10.1038/s41592-022-01639-4



