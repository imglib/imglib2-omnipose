/*-
 * #%L
 * Running Omnipose from Java with Appose, using ImgLib2 data structure.
 * %%
 * Copyright (C) 2026 Appose developpers
 * %%
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 * 
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * 3. Neither the name of the ImgLib2 nor the names of its contributors
 *    may be used to endorse or promote products derived from this software without
 *    specific prior written permission.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT,
 * INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
 * BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF
 * LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE
 * OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED
 * OF THE POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */
package net.imglib2.omnipose;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.imglib2.omnipose.util.AxisInfo;

public class OmniposeParameters
{

	public final OmniposeBuiltinModels buitInModel;

	public final String customModel;

	// Core parameters

	public final List< Integer > channels;

	public final double diameter;

	// Thresholds

	public final double flowThreshold;

	public final double maskThreshold;

	// Normalization & pre-processing

	public final boolean normalize;

	public final boolean resample;

	// 3D processing

	public final boolean do3D;

	public final double anisotropy;

	public final double stitchThreshold;

	// Advanced parameters

	public final boolean useGpu;

	public final double minSize;

	// Advanced processing

	public final double tileOverlap;

	public final boolean computeFlows;

	public final int nIter;

	public final String torchVersion;

	private OmniposeParameters(
			final OmniposeBuiltinModels buitInModel,
			final List< Integer > channels,
			final String customModel,
			final double diameter,
			final boolean do3D,
			final boolean normalize,
			final double flowThreshold,
			final double maskThreshold,
			final boolean useGpu,
			final double minSize,
			final double anisotropy,
			final double stitchThreshold,
			final boolean resample,
			final double tileOverlap,
			final boolean computeFlows,
			final int nIter,
			final String torchVersion )
	{
		this.buitInModel = buitInModel;
		this.channels = channels;
		this.customModel = customModel;
		this.diameter = diameter;
		this.do3D = do3D;
		this.normalize = normalize;
		this.flowThreshold = flowThreshold;
		this.maskThreshold = maskThreshold;
		this.useGpu = useGpu;
		this.minSize = minSize;
		this.anisotropy = anisotropy;
		this.stitchThreshold = stitchThreshold;
		this.resample = resample;
		this.tileOverlap = tileOverlap;
		this.computeFlows = computeFlows;
		this.nIter = nIter;
		this.torchVersion = torchVersion;
	}

	/**
	 * Creates a parameters map suitable for passing to Appose, with the
	 * parameter values stored in this object.
	 * <p>
	 * Important: the input image NDArray, and the requested output dtype, are
	 * added to the map elsewhere.
	 *
	 * @param axisInfo
	 *            the AxisInfo of the input image, used to derive the axis
	 *            indices that Omnipose expects.
	 * @return a new map.
	 */
	public Map< String, Object > toApposeMap( final AxisInfo axisInfo )
	{
		final Map< String, Object > inputs = new HashMap<>();

		final boolean isBuiltInModel = customModel == null || customModel.equals( "" );
		inputs.put( "model_name", isBuiltInModel ? buitInModel.modelName() : null );
		// return null if custom model
		inputs.put( "custom_model", isBuiltInModel ? null : customModel );

		inputs.put( "chan1", channels.get( 0 ) );
		inputs.put( "chan2", channels.get( 1 ) );

		// Input shape
		final AxisInfo axisInfoPython = axisInfo.toPython();
		inputs.put( "t_axis", axisInfoPython.t() < 0 ? null : axisInfoPython.t() );
		inputs.put( "z_axis", axisInfoPython.z() < 0 ? null : axisInfoPython.z() );
		inputs.put( "channel_axis", axisInfoPython.c() < 0 ? null : axisInfoPython.c() );

		// Other params.
		inputs.put( "use_3D", do3D );
		inputs.put( "diameter", diameter );
		inputs.put( "stitch_threshold", stitchThreshold );
		inputs.put( "anisotropy", anisotropy );
		inputs.put( "compute_flows", computeFlows );
		inputs.put( "resample", resample );
		inputs.put( "normalize", normalize );
		inputs.put( "flow_threshold", flowThreshold );
		inputs.put( "mask_threshold", maskThreshold );
		inputs.put( "min_size", minSize );
		inputs.put( "tile_overlap", tileOverlap );
		inputs.put( "niter", nIter <= 0 ? null : nIter );
		inputs.put( "use_gpu", useGpu );

		return inputs;
	}

	public static class Builder
	{

		private OmniposeBuiltinModels model = OmniposeBuiltinModels.BACT_PHASE_AFFINITY;

		private String customModel = null;

		// Core parameters

		private double diameter = 5.0;

		private List< Integer > channels = List.of( 0, 0 );;

		// Thresholds

		private double flowThreshold = 0.4;

		private double maskThreshold = 0.0;

		// Normalization & pre-processing

		private boolean normalize = true;

		private boolean resample = true;

		// 3D processing

		private boolean do3D = false;

		private double anisotropy = 1.0;

		private double stitchThreshold = 0.0;

		// Advanced parameters

		private boolean useGpu = true;

		private double minSize = 15.0;

		// Advanced processing

		private double tileOverlap = 0.1;

		private boolean computeFlows = false;

		private int nIter = 200;

		private String torchVersion = "cpu";

		public Builder customModel( final String customModel )
		{
			this.customModel = customModel;
			return this;
		}

		public Builder channels( final int channel1, final int channel2 )
		{
			this.channels = Arrays.asList( channel1, channel2 );
			return this;
		}

		public Builder diameter( final double diameter )
		{
			this.diameter = diameter;
			return this;
		}

		public Builder do3D( final boolean do3D )
		{
			this.do3D = do3D;
			return this;
		}

		public Builder normalize( final boolean normalize )
		{
			this.normalize = normalize;
			return this;
		}

		public Builder flowThreshold( final double flowThreshold )
		{
			this.flowThreshold = flowThreshold;
			return this;
		}

		public Builder maskThreshold( final double maskThreshold )
		{
			this.maskThreshold = maskThreshold;
			return this;
		}

		public Builder useGpu( final boolean useGpu )
		{
			this.useGpu = useGpu;
			return this;
		}

		public Builder minSize( final double minSize )
		{
			this.minSize = minSize;
			return this;
		}

		public Builder anisotropy( final double anisotropy )
		{
			this.anisotropy = anisotropy;
			return this;
		}

		public Builder stitchThreshold( final double stitchThreshold )
		{
			this.stitchThreshold = stitchThreshold;
			return this;
		}

		public Builder resample( final boolean resample )
		{
			this.resample = resample;
			return this;
		}

		public Builder tileOverlap( final double tileOverlap )
		{
			this.tileOverlap = tileOverlap;
			return this;
		}

		public Builder computeFlows( final boolean computeFlows )
		{
			this.computeFlows = computeFlows;
			return this;
		}

		public Builder nIter( final int nIter )
		{
			this.nIter = nIter;
			return this;
		}

		public Builder torchVersion( final String torchVersion )
		{
			this.torchVersion = torchVersion;
			return this;
		}

		public Builder model( final OmniposeBuiltinModels model )
		{
			this.model = model;
			return this;
		}

		public OmniposeParameters build()
		{
			return new OmniposeParameters(
					model, channels, customModel, diameter, do3D, normalize,
					flowThreshold, maskThreshold, useGpu, minSize,
					anisotropy, stitchThreshold, resample, tileOverlap,
					computeFlows, nIter, torchVersion );
		}

	}

	public static Builder builder()
	{
		return new Builder();
	}
}
