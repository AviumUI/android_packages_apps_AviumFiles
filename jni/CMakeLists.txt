cmake_minimum_required(VERSION 3.22.1)
project(aviumfiles_archive LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(7zip_format7zf STATIC
    ../third_party/7zip/C/7zBuf2.c
    ../third_party/7zip/C/7zCrc.c
    ../third_party/7zip/C/7zCrcOpt.c
    ../third_party/7zip/C/7zStream.c
    ../third_party/7zip/C/Aes.c
    ../third_party/7zip/C/AesOpt.c
    ../third_party/7zip/C/Alloc.c
    ../third_party/7zip/C/Bcj2.c
    ../third_party/7zip/C/Bcj2Enc.c
    ../third_party/7zip/C/Blake2s.c
    ../third_party/7zip/C/Bra.c
    ../third_party/7zip/C/Bra86.c
    ../third_party/7zip/C/BraIA64.c
    ../third_party/7zip/C/BwtSort.c
    ../third_party/7zip/C/CpuArch.c
    ../third_party/7zip/C/Delta.c
    ../third_party/7zip/C/HuffEnc.c
    ../third_party/7zip/C/LzFind.c
    ../third_party/7zip/C/LzFindMt.c
    ../third_party/7zip/C/LzFindOpt.c
    ../third_party/7zip/C/Lzma2Dec.c
    ../third_party/7zip/C/Lzma2DecMt.c
    ../third_party/7zip/C/Lzma2Enc.c
    ../third_party/7zip/C/LzmaDec.c
    ../third_party/7zip/C/LzmaEnc.c
    ../third_party/7zip/C/Md5.c
    ../third_party/7zip/C/MtCoder.c
    ../third_party/7zip/C/MtDec.c
    ../third_party/7zip/C/Ppmd7.c
    ../third_party/7zip/C/Ppmd7Dec.c
    ../third_party/7zip/C/Ppmd7Enc.c
    ../third_party/7zip/C/Ppmd7aDec.c
    ../third_party/7zip/C/Ppmd8.c
    ../third_party/7zip/C/Ppmd8Dec.c
    ../third_party/7zip/C/Ppmd8Enc.c
    ../third_party/7zip/C/Sha1.c
    ../third_party/7zip/C/Sha1Opt.c
    ../third_party/7zip/C/Sha256.c
    ../third_party/7zip/C/Sha256Opt.c
    ../third_party/7zip/C/Sha3.c
    ../third_party/7zip/C/Sha512.c
    ../third_party/7zip/C/Sha512Opt.c
    ../third_party/7zip/C/Sort.c
    ../third_party/7zip/C/SwapBytes.c
    ../third_party/7zip/C/Threads.c
    ../third_party/7zip/C/Xxh64.c
    ../third_party/7zip/C/Xz.c
    ../third_party/7zip/C/XzCrc64.c
    ../third_party/7zip/C/XzCrc64Opt.c
    ../third_party/7zip/C/XzDec.c
    ../third_party/7zip/C/XzEnc.c
    ../third_party/7zip/C/XzIn.c
    ../third_party/7zip/C/ZstdDec.c
    ../third_party/7zip/CPP/7zip/Archive/7z/7zCompressionMode.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zDecode.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zEncode.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zExtract.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zFolderInStream.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zHandlerOut.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zHeader.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zIn.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zOut.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zProperties.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zRegister.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zSpecStream.cpp
    ../third_party/7zip/CPP/7zip/Archive/7z/7zUpdate.cpp
    ../third_party/7zip/CPP/7zip/Archive/ApfsHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/ApmHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/ArHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/ArchiveExports.cpp
    ../third_party/7zip/CPP/7zip/Archive/ArjHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Base64Handler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Bz2Handler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Cab/CabBlockInStream.cpp
    ../third_party/7zip/CPP/7zip/Archive/Cab/CabHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Cab/CabHeader.cpp
    ../third_party/7zip/CPP/7zip/Archive/Cab/CabIn.cpp
    ../third_party/7zip/CPP/7zip/Archive/Cab/CabRegister.cpp
    ../third_party/7zip/CPP/7zip/Archive/Chm/ChmHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Chm/ChmIn.cpp
    ../third_party/7zip/CPP/7zip/Archive/ComHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/CoderMixer2.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/DummyOutStream.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/FindSignature.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/HandlerOut.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/InStreamWithCRC.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/ItemNameUtils.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/MultiStream.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/OutStreamWithCRC.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/OutStreamWithSha1.cpp
    ../third_party/7zip/CPP/7zip/Archive/Common/ParseProperties.cpp
    ../third_party/7zip/CPP/7zip/Archive/CpioHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/CramfsHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/DeflateProps.cpp
    ../third_party/7zip/CPP/7zip/Archive/DllExports2.cpp
    ../third_party/7zip/CPP/7zip/Archive/DmgHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/ElfHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/ExtHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/FatHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/FlvHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/GptHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/GzHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/HandlerCont.cpp
    ../third_party/7zip/CPP/7zip/Archive/HfsHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/IhexHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Iso/IsoHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Iso/IsoHeader.cpp
    ../third_party/7zip/CPP/7zip/Archive/Iso/IsoIn.cpp
    ../third_party/7zip/CPP/7zip/Archive/Iso/IsoRegister.cpp
    ../third_party/7zip/CPP/7zip/Archive/LpHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/LzhHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/LzmaHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/MachoHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/MbrHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/MslzHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/MubHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Nsis/NsisDecode.cpp
    ../third_party/7zip/CPP/7zip/Archive/Nsis/NsisHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Nsis/NsisIn.cpp
    ../third_party/7zip/CPP/7zip/Archive/Nsis/NsisRegister.cpp
    ../third_party/7zip/CPP/7zip/Archive/NtfsHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/PeHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/PpmdHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/QcowHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Rar/Rar5Handler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Rar/RarHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/RpmHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/SparseHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/SplitHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/SquashfsHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/SwfHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Tar/TarHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Tar/TarHandlerOut.cpp
    ../third_party/7zip/CPP/7zip/Archive/Tar/TarHeader.cpp
    ../third_party/7zip/CPP/7zip/Archive/Tar/TarIn.cpp
    ../third_party/7zip/CPP/7zip/Archive/Tar/TarOut.cpp
    ../third_party/7zip/CPP/7zip/Archive/Tar/TarRegister.cpp
    ../third_party/7zip/CPP/7zip/Archive/Tar/TarUpdate.cpp
    ../third_party/7zip/CPP/7zip/Archive/Udf/UdfHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Udf/UdfIn.cpp
    ../third_party/7zip/CPP/7zip/Archive/UefiHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/VdiHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/VhdHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/VhdxHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/VmdkHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Wim/WimHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Wim/WimHandlerOut.cpp
    ../third_party/7zip/CPP/7zip/Archive/Wim/WimIn.cpp
    ../third_party/7zip/CPP/7zip/Archive/Wim/WimRegister.cpp
    ../third_party/7zip/CPP/7zip/Archive/XarHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/XzHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/ZHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Zip/ZipAddCommon.cpp
    ../third_party/7zip/CPP/7zip/Archive/Zip/ZipHandler.cpp
    ../third_party/7zip/CPP/7zip/Archive/Zip/ZipHandlerOut.cpp
    ../third_party/7zip/CPP/7zip/Archive/Zip/ZipIn.cpp
    ../third_party/7zip/CPP/7zip/Archive/Zip/ZipItem.cpp
    ../third_party/7zip/CPP/7zip/Archive/Zip/ZipOut.cpp
    ../third_party/7zip/CPP/7zip/Archive/Zip/ZipRegister.cpp
    ../third_party/7zip/CPP/7zip/Archive/Zip/ZipUpdate.cpp
    ../third_party/7zip/CPP/7zip/Archive/ZstdHandler.cpp
    ../third_party/7zip/CPP/7zip/Common/CWrappers.cpp
    ../third_party/7zip/CPP/7zip/Common/CreateCoder.cpp
    ../third_party/7zip/CPP/7zip/Common/FilterCoder.cpp
    ../third_party/7zip/CPP/7zip/Common/InBuffer.cpp
    ../third_party/7zip/CPP/7zip/Common/InOutTempBuffer.cpp
    ../third_party/7zip/CPP/7zip/Common/LimitedStreams.cpp
    ../third_party/7zip/CPP/7zip/Common/LockedStream.cpp
    ../third_party/7zip/CPP/7zip/Common/MemBlocks.cpp
    ../third_party/7zip/CPP/7zip/Common/MethodId.cpp
    ../third_party/7zip/CPP/7zip/Common/MethodProps.cpp
    ../third_party/7zip/CPP/7zip/Common/OffsetStream.cpp
    ../third_party/7zip/CPP/7zip/Common/OutBuffer.cpp
    ../third_party/7zip/CPP/7zip/Common/OutMemStream.cpp
    ../third_party/7zip/CPP/7zip/Common/ProgressMt.cpp
    ../third_party/7zip/CPP/7zip/Common/ProgressUtils.cpp
    ../third_party/7zip/CPP/7zip/Common/PropId.cpp
    ../third_party/7zip/CPP/7zip/Common/StreamBinder.cpp
    ../third_party/7zip/CPP/7zip/Common/StreamObjects.cpp
    ../third_party/7zip/CPP/7zip/Common/StreamUtils.cpp
    ../third_party/7zip/CPP/7zip/Common/UniqBlocks.cpp
    ../third_party/7zip/CPP/7zip/Common/VirtThread.cpp
    ../third_party/7zip/CPP/7zip/Compress/BZip2Crc.cpp
    ../third_party/7zip/CPP/7zip/Compress/BZip2Decoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/BZip2Encoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/BZip2Register.cpp
    ../third_party/7zip/CPP/7zip/Compress/Bcj2Coder.cpp
    ../third_party/7zip/CPP/7zip/Compress/Bcj2Register.cpp
    ../third_party/7zip/CPP/7zip/Compress/BcjCoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/BcjRegister.cpp
    ../third_party/7zip/CPP/7zip/Compress/BitlDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/BranchMisc.cpp
    ../third_party/7zip/CPP/7zip/Compress/BranchRegister.cpp
    ../third_party/7zip/CPP/7zip/Compress/ByteSwap.cpp
    ../third_party/7zip/CPP/7zip/Compress/CodecExports.cpp
    ../third_party/7zip/CPP/7zip/Compress/CopyCoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/CopyRegister.cpp
    ../third_party/7zip/CPP/7zip/Compress/Deflate64Register.cpp
    ../third_party/7zip/CPP/7zip/Compress/DeflateDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/DeflateEncoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/DeflateRegister.cpp
    ../third_party/7zip/CPP/7zip/Compress/DeltaFilter.cpp
    ../third_party/7zip/CPP/7zip/Compress/ImplodeDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/LzOutWindow.cpp
    ../third_party/7zip/CPP/7zip/Compress/LzfseDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/LzhDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/Lzma2Decoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/Lzma2Encoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/Lzma2Register.cpp
    ../third_party/7zip/CPP/7zip/Compress/LzmaDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/LzmaEncoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/LzmaRegister.cpp
    ../third_party/7zip/CPP/7zip/Compress/LzmsDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/LzxDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/PpmdDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/PpmdEncoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/PpmdRegister.cpp
    ../third_party/7zip/CPP/7zip/Compress/PpmdZip.cpp
    ../third_party/7zip/CPP/7zip/Compress/QuantumDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/Rar1Decoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/Rar2Decoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/Rar3Decoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/Rar3Vm.cpp
    ../third_party/7zip/CPP/7zip/Compress/Rar5Decoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/RarCodecsRegister.cpp
    ../third_party/7zip/CPP/7zip/Compress/ShrinkDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/XpressDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/XzDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/XzEncoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/ZDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/ZlibDecoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/ZlibEncoder.cpp
    ../third_party/7zip/CPP/7zip/Compress/ZstdDecoder.cpp
    ../third_party/7zip/CPP/7zip/Crypto/7zAes.cpp
    ../third_party/7zip/CPP/7zip/Crypto/7zAesRegister.cpp
    ../third_party/7zip/CPP/7zip/Crypto/HmacSha1.cpp
    ../third_party/7zip/CPP/7zip/Crypto/HmacSha256.cpp
    ../third_party/7zip/CPP/7zip/Crypto/MyAes.cpp
    ../third_party/7zip/CPP/7zip/Crypto/MyAesReg.cpp
    ../third_party/7zip/CPP/7zip/Crypto/Pbkdf2HmacSha1.cpp
    ../third_party/7zip/CPP/7zip/Crypto/RandGen.cpp
    ../third_party/7zip/CPP/7zip/Crypto/Rar20Crypto.cpp
    ../third_party/7zip/CPP/7zip/Crypto/Rar5Aes.cpp
    ../third_party/7zip/CPP/7zip/Crypto/RarAes.cpp
    ../third_party/7zip/CPP/7zip/Crypto/WzAes.cpp
    ../third_party/7zip/CPP/7zip/Crypto/ZipCrypto.cpp
    ../third_party/7zip/CPP/7zip/Crypto/ZipStrong.cpp
    ../third_party/7zip/CPP/Common/CRC.cpp
    ../third_party/7zip/CPP/Common/CrcReg.cpp
    ../third_party/7zip/CPP/Common/DynLimBuf.cpp
    ../third_party/7zip/CPP/Common/IntToString.cpp
    ../third_party/7zip/CPP/Common/LzFindPrepare.cpp
    ../third_party/7zip/CPP/Common/Md5Reg.cpp
    ../third_party/7zip/CPP/Common/MyMap.cpp
    ../third_party/7zip/CPP/Common/MyString.cpp
    ../third_party/7zip/CPP/Common/MyVector.cpp
    ../third_party/7zip/CPP/Common/MyWindows.cpp
    ../third_party/7zip/CPP/Common/MyXml.cpp
    ../third_party/7zip/CPP/Common/NewHandler.cpp
    ../third_party/7zip/CPP/Common/Sha1Prepare.cpp
    ../third_party/7zip/CPP/Common/Sha1Reg.cpp
    ../third_party/7zip/CPP/Common/Sha256Prepare.cpp
    ../third_party/7zip/CPP/Common/Sha256Reg.cpp
    ../third_party/7zip/CPP/Common/Sha3Reg.cpp
    ../third_party/7zip/CPP/Common/Sha512Prepare.cpp
    ../third_party/7zip/CPP/Common/Sha512Reg.cpp
    ../third_party/7zip/CPP/Common/StringConvert.cpp
    ../third_party/7zip/CPP/Common/StringToInt.cpp
    ../third_party/7zip/CPP/Common/UTFConvert.cpp
    ../third_party/7zip/CPP/Common/Wildcard.cpp
    ../third_party/7zip/CPP/Common/Xxh64Reg.cpp
    ../third_party/7zip/CPP/Common/XzCrc64Init.cpp
    ../third_party/7zip/CPP/Common/XzCrc64Reg.cpp
    ../third_party/7zip/CPP/Windows/FileDir.cpp
    ../third_party/7zip/CPP/Windows/FileFind.cpp
    ../third_party/7zip/CPP/Windows/FileIO.cpp
    ../third_party/7zip/CPP/Windows/FileName.cpp
    ../third_party/7zip/CPP/Windows/PropVariant.cpp
    ../third_party/7zip/CPP/Windows/PropVariantConv.cpp
    ../third_party/7zip/CPP/Windows/PropVariantUtils.cpp
    ../third_party/7zip/CPP/Windows/Synchronization.cpp
    ../third_party/7zip/CPP/Windows/System.cpp
    ../third_party/7zip/CPP/Windows/TimeUtils.cpp
)

target_include_directories(7zip_format7zf PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/7zip/C
    ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/7zip/CPP
)

target_compile_definitions(7zip_format7zf PUBLIC
    _REENTRANT
    _FILE_OFFSET_BITS=64
    _LARGEFILE_SOURCE
    UNICODE
    _UNICODE
    Z7_AFFINITY_DISABLE
)

target_compile_options(7zip_format7zf PRIVATE
    -O2
    -Wno-error
    -Wno-unused-parameter
    -Wno-unused-variable
    -Wno-unused-function
    -Wno-unused-but-set-variable
    -Wno-sign-compare
    -Wno-missing-field-initializers
    -Wno-implicit-fallthrough
    -Wno-switch
    -Wno-parentheses
    -Wno-deprecated-declarations
    -Wno-format
    $<$<COMPILE_LANGUAGE:CXX>:-fexceptions>
    $<$<COMPILE_LANGUAGE:CXX>:-Wno-reorder-ctor>
    $<$<COMPILE_LANGUAGE:CXX>:-Wno-non-virtual-dtor>
    $<$<COMPILE_LANGUAGE:CXX>:-Wno-overloaded-virtual>
)

file(GLOB BROTLI_SRCS
    ../third_party/brotli/c/common/*.c
    ../third_party/brotli/c/dec/*.c
    ../third_party/brotli/c/enc/*.c
)

add_library(avium_brotli STATIC ${BROTLI_SRCS})

target_include_directories(avium_brotli PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/brotli/c/include
)

target_compile_options(avium_brotli PRIVATE
    -O2
    -Wno-error
    -Wno-unused-parameter
    -Wno-sign-compare
)

add_library(aviumfiles_archive SHARED
    archive_jni.cpp
)

target_compile_options(aviumfiles_archive PRIVATE
    -O2
    -Wall
    -Wextra
    -Wno-unused-parameter
    -fexceptions
)

find_library(log-lib log)

target_link_libraries(aviumfiles_archive
    PRIVATE
        -Wl,--whole-archive
        7zip_format7zf
        -Wl,--no-whole-archive
        avium_brotli
        ${log-lib}
)

add_executable(aviumfiles_rootd
    rootd_main.cpp
)

set_target_properties(aviumfiles_rootd PROPERTIES
    OUTPUT_NAME "aviumfiles_rootd"
    PREFIX "lib"
    SUFFIX ".so"
)

target_compile_definitions(aviumfiles_rootd PRIVATE
    _FILE_OFFSET_BITS=64
)

target_compile_options(aviumfiles_rootd PRIVATE
    -O2
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_libraries(aviumfiles_rootd
    PRIVATE
        ${log-lib}
)
